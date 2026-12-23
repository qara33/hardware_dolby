/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.data

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.Log
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.DolbyConstants.DsParam
import org.lunaris.dolby.R
import org.lunaris.dolby.audio.DolbyAudioEffect
import org.lunaris.dolby.domain.models.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class DolbyRepository(private val context: Context) : AutoCloseable {

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val disableOnA2dp = context.resources.getBoolean(R.bool.dolby_disable_on_a2dp)
    private var dolbyEffect: DolbyAudioEffect?
        get() = sharedEffect
        set(value) {
            sharedEffect = value
        }

    private val defaultPrefs = context.getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
    private val presetsPrefs = context.getSharedPreferences(DolbyConstants.PREF_FILE_PRESETS, Context.MODE_PRIVATE)
    
    private val _isOnSpeaker = MutableStateFlow(checkIsOnSpeaker())
    val isOnSpeaker: StateFlow<Boolean> = _isOnSpeaker.asStateFlow()
    
    private val _currentProfile = MutableStateFlow(0)
    val currentProfile: StateFlow<Int> = _currentProfile.asStateFlow()

    val stereoWideningSupported = context.resources.getBoolean(R.bool.dolby_stereo_widening_supported)
    val volumeLevelerSupported = context.resources.getBoolean(R.bool.dolby_volume_leveler_supported)
    
    @Volatile
    private var isReleased = false
    
    private var cachedPresets: List<EqualizerPreset>? = null
    private val presetCacheLock = Any()
    private val effectLock = sharedEffectLock

    init {
        synchronized(sharedEffectLock) {
            activeRepositoryCount++
            if (shouldReleaseForA2dp()) {
                releaseEffectLocked()
            } else if (sharedEffect == null && defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, false)) {
                runCatching { createDolbyEffect() }
                    .onSuccess { sharedEffect = it }
            }
        }
    }

    private fun createDolbyEffect(): DolbyAudioEffect {
        return try {
            DolbyAudioEffect(EFFECT_PRIORITY, audioSession = 0)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Failed to create Dolby effect: ${e.message}")
            throw e
        }
    }

    private fun releaseEffectLocked() {
        dolbyEffect?.let { effect ->
            runCatching { effect.release() }
            dolbyEffect = null
        }
    }

    private fun ensureEffectLocked(): DolbyAudioEffect? {
        if (isReleased || shouldReleaseForA2dp()) {
            releaseEffectLocked()
            return null
        }
        var effect = dolbyEffect
        if (effect == null) {
            effect = createDolbyEffect()
            dolbyEffect = effect
        }
        return effect
    }

    private fun checkEffect(restoreState: Boolean = true): DolbyAudioEffect? {
        if (isReleased) {
            DolbyConstants.dlog(TAG, "Repository released, skipping effect check")
            return null
        }
        if (shouldReleaseForA2dp()) {
            releaseEffectLocked()
            return null
        }

        return try {
            var effect = dolbyEffect
            if (effect == null || !effect.hasControl()) {
                DolbyConstants.dlog(TAG, "Lost audio effect control, recreating")
                releaseEffectLocked()
                effect = createDolbyEffect()
                dolbyEffect = effect
                if (restoreState && !shouldBypassDolbyProcessing()) {
                    effect.dsOn = defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, false)
                    restoreSavedProfileIfNeeded(effect)
                }
            }
            effect
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error checking effect: ${e.message}")
            dolbyEffect
        }
    }

    private fun isOnA2dp(): Boolean {
        return try {
            val device = audioManager.getDevicesForAttributes(ATTRIBUTES_MEDIA).firstOrNull()
                ?: return false
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error checking A2DP state: ${e.message}")
            false
        }
    }

    private fun shouldReleaseForA2dp(): Boolean = disableOnA2dp && isOnA2dp()

    private fun readSavedProfile(): Int? {
        return defaultPrefs.getString(DolbyConstants.PREF_PROFILE, null)
            ?.toIntOrNull()
    }

    private fun isCommunicationMode(mode: Int = audioManager.mode): Boolean {
        return mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_IN_CALL
    }

    private fun shouldBypassDolbyProcessing(): Boolean {
        return communicationBypassForced || isCommunicationMode()
    }

    fun setCommunicationBypassActive(active: Boolean) {
        communicationBypassForced = active
        DolbyConstants.dlog(TAG, "Communication bypass active: $active")
    }

    private fun restoreSavedProfileIfNeeded(effect: DolbyAudioEffect) {
        val savedProfile = readSavedProfile() ?: return
        if (effect.profile != savedProfile) {
            effect.profile = savedProfile
        }
        restoreProfilePreset(effect, savedProfile)
        applyProfileSettings(effect, savedProfile)
    }

    private fun applyProfileSettings(effect: DolbyAudioEffect, profile: Int) {
        try {
            val prefs = getProfilePrefs(profile)

            if (prefs.contains(DolbyConstants.PREF_IEQ)) {
                val ieqPreset = prefs.getString(DolbyConstants.PREF_IEQ, "0")?.toIntOrNull() ?: 0
                effect.setDapParameter(DsParam.IEQ_PRESET, ieqPreset, profile)
            }

            if (prefs.contains(DolbyConstants.PREF_HP_VIRTUALIZER)) {
                val hpVirtualizer = prefs.getBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, false)
                effect.setDapParameter(DsParam.HEADPHONE_VIRTUALIZER, hpVirtualizer, profile)
            }

            if (prefs.contains(DolbyConstants.PREF_SPK_VIRTUALIZER)) {
                val spkVirtualizer = prefs.getBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, false)
                effect.setDapParameter(DsParam.SPEAKER_VIRTUALIZER, spkVirtualizer, profile)
            }

            if (stereoWideningSupported && prefs.contains(DolbyConstants.PREF_STEREO_WIDENING)) {
                val stereoWidening = prefs.getInt(DolbyConstants.PREF_STEREO_WIDENING, 32)
                effect.setDapParameter(DsParam.STEREO_WIDENING_AMOUNT, stereoWidening, profile)
            }

            if (prefs.contains(DolbyConstants.PREF_DIALOGUE)) {
                val dialogueEnabled = prefs.getBoolean(DolbyConstants.PREF_DIALOGUE, false)
                effect.setDapParameter(DsParam.DIALOGUE_ENHANCER_ENABLE, dialogueEnabled, profile)
            }

            if (prefs.contains(DolbyConstants.PREF_DIALOGUE_AMOUNT)) {
                val dialogueAmount = prefs.getInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, 6)
                effect.setDapParameter(DsParam.DIALOGUE_ENHANCER_AMOUNT, dialogueAmount, profile)
            }

            if (prefs.contains(DolbyConstants.PREF_BASS)) {
                val bassEnabled = prefs.getBoolean(DolbyConstants.PREF_BASS, false)
                effect.setDapParameter(DsParam.BASS_ENHANCER_ENABLE, bassEnabled, profile)
            }

            if (volumeLevelerSupported && prefs.contains(DolbyConstants.PREF_VOLUME)) {
                val volumeLeveler = prefs.getBoolean(DolbyConstants.PREF_VOLUME, true)
                effect.setDapParameter(DsParam.VOLUME_LEVELER_ENABLE, volumeLeveler, profile)
            }

            DolbyConstants.dlog(TAG, "Successfully restored saved overrides for profile $profile")
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Failed to restore profile settings: ${e.message}")
        }
    }

    fun applySavedState() {
        synchronized(effectLock) {
            if (isReleased) return
            if (shouldReleaseForA2dp()) {
                releaseEffectLocked()
                return
            }
            val effect = checkEffect(restoreState = false) ?: return
            try {
                applySavedStateInternal(effect)
            } catch (e: RuntimeException) {
                // The effect may reject parameters if control was lost; recreate once.
                Log.w(TAG, "Failed to apply saved state, recreating effect: ${e.message}")
                try {
                    releaseEffectLocked()
                    val recreated = ensureEffectLocked() ?: return
                    applySavedStateInternal(recreated)
                } catch (e: RuntimeException) {
                    Log.e(TAG, "Failed to apply saved state: ${e.message}")
                }
            }
        }
    }

    private fun applySavedStateInternal(effect: DolbyAudioEffect) {
        val savedEnabled = defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, false)
        val runtimeEnabled = savedEnabled && !shouldBypassDolbyProcessing()
        effect.dsOn = runtimeEnabled
        if (runtimeEnabled) {
            restoreSavedProfileIfNeeded(effect)
        } else if (savedEnabled) {
            DolbyConstants.dlog(TAG, "Deferring Dolby restore while communication bypass is active")
        }
    }

    private fun checkIsOnSpeaker(): Boolean {
        return try {
            val device = audioManager.getDevicesForAttributes(ATTRIBUTES_MEDIA)[0]
            device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error checking speaker state: ${e.message}")
            false
        }
    }

    fun updateSpeakerState() {
        if (isReleased) return
        _isOnSpeaker.value = checkIsOnSpeaker()
        if (disableOnA2dp) {
            synchronized(effectLock) {
                if (isReleased) return
                if (shouldReleaseForA2dp()) {
                    releaseEffectLocked()
                } else if (dolbyEffect == null && defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, false)) {
                    val effect = ensureEffectLocked() ?: return
                    runCatching { applySavedStateInternal(effect) }
                        .onFailure { Log.w(TAG, "Failed to restore Dolby after A2DP: ${it.message}") }
                }
            }
        }
    }

    fun getDolbyEnabled(): Boolean {
        val savedEnabled = defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, false)
        if (shouldBypassDolbyProcessing() || shouldReleaseForA2dp()) {
            return savedEnabled
        }

        return synchronized(effectLock) {
            if (isReleased) return@synchronized savedEnabled
            val effect = dolbyEffect ?: return@synchronized savedEnabled
            try {
                effect.dsOn
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting Dolby enabled state: ${e.message}")
                savedEnabled
            }
        }
    }

    fun setDolbyEnabled(enabled: Boolean) {
        if (isReleased) return

        defaultPrefs.edit().putBoolean(DolbyConstants.PREF_ENABLE, enabled).apply()

        synchronized(effectLock) {
            if (isReleased) return
            if (shouldReleaseForA2dp()) {
                releaseEffectLocked()
                return
            }
            if (!enabled && dolbyEffect == null) {
                return
            }
            try {
                val effect = checkEffect() ?: return
                val runtimeEnabled = enabled && !shouldBypassDolbyProcessing()
                effect.dsOn = runtimeEnabled
                if (enabled && !runtimeEnabled) {
                    DolbyConstants.dlog(TAG, "Dolby enable deferred while communication bypass is active")
                }
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting Dolby enabled: ${e.message}")
            }
        }
    }

    fun getCurrentProfile(): Int {
        if (shouldBypassDolbyProcessing() || shouldReleaseForA2dp()) {
            return readSavedProfile() ?: _currentProfile.value
        }

        return synchronized(effectLock) {
            if (isReleased) return@synchronized readSavedProfile() ?: _currentProfile.value
            if (dolbyEffect == null && !defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, false)) {
                return@synchronized readSavedProfile() ?: _currentProfile.value
            }
            val effect = checkEffect() ?: return@synchronized readSavedProfile() ?: _currentProfile.value
            try {
                effect.profile
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting current profile: ${e.message}")
                readSavedProfile() ?: 0
            }
        }
    }

    fun setCurrentProfile(profile: Int) {
        if (isReleased) return

        defaultPrefs.edit().putString(DolbyConstants.PREF_PROFILE, profile.toString()).apply()

        if (shouldBypassDolbyProcessing() || shouldReleaseForA2dp()) {
            if (shouldReleaseForA2dp()) {
                synchronized(effectLock) { releaseEffectLocked() }
            }
            _currentProfile.value = profile
            DolbyConstants.dlog(TAG, "Profile $profile saved and deferred until bypass ends")
            return
        }

        var applied = false
        synchronized(effectLock) {
            if (isReleased) return
            try {
                val effect = checkEffect() ?: return
                applyProfileChangeLocked(effect, profile)
                applied = true
            } catch (e: RuntimeException) {
                // Switching profile on a stale/lost effect can throw or clear enable state;
                // recreate once and re-apply before notifying UI observers.
                Log.w(TAG, "Profile switch failed, recreating effect: ${e.message}")
                try {
                    releaseEffectLocked()
                    val recreated = ensureEffectLocked() ?: return
                    applyProfileChangeLocked(recreated, profile)
                    applied = true
                } catch (e2: Exception) {
                    DolbyConstants.dlog(TAG, "Error setting current profile: ${e2.message}")
                }
            }
        }

        // Emit after the effect update finishes so UI loadSettings() does not race
        // against EFFECT_PARAM_PROFILE and read a transient disabled state.
        if (applied) {
            _currentProfile.value = profile
        }
    }

    private fun applyProfileChangeLocked(effect: DolbyAudioEffect, profile: Int) {
        val savedEnabled = defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, false)
        effect.profile = profile
        if (!verifyProfileSaved(profile)) {
            DolbyConstants.dlog(TAG, "WARNING: Profile may not have been saved correctly!")
        }
        restoreProfilePreset(effect, profile)
        applyProfileSettings(effect, profile)
        if (savedEnabled && !shouldBypassDolbyProcessing()) {
            // Some DMS/AIDL effect builds reset dsOn when changing profiles.
            val enabledNow = runCatching { effect.dsOn }.getOrDefault(false)
            if (!enabledNow) {
                effect.dsOn = true
            }
        }
        DolbyConstants.dlog(TAG, "Profile set to: $profile")
    }

    private fun restoreProfilePreset(effect: DolbyAudioEffect, profile: Int) {
        try {
            val prefs = getProfilePrefs(profile)
            val savedPresetGains = prefs.getString(DolbyConstants.PREF_PRESET, null)
            
            if (savedPresetGains != null) {
                val gains = savedPresetGains.split(",").mapNotNull { it.toIntOrNull() }.toIntArray()
                if (gains.size == 20) {
                    effect.setDapParameter(DsParam.GEQ_BAND_GAINS, gains, profile)
                    DolbyConstants.dlog(TAG, "Restored preset for profile $profile")
                }
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Failed to restore preset for profile $profile: ${e.message}")
        }
    }

    fun verifyProfileSaved(profile: Int): Boolean {
        val prefs = defaultPrefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull()
        val saved = prefs == profile
        DolbyConstants.dlog(TAG, "Profile verification: requested=$profile, saved=$prefs, match=$saved")
        return saved
    }

    private fun getProfilePrefs(profile: Int): SharedPreferences {
        return context.getSharedPreferences("profile_$profile", Context.MODE_PRIVATE)
    }

    fun getBandMode(): BandMode {
        val mode = defaultPrefs.getString(DolbyConstants.PREF_BAND_MODE, "10")
        return when (mode) {
            "10" -> BandMode.TEN_BAND
            "15" -> BandMode.FIFTEEN_BAND
            "20" -> BandMode.TWENTY_BAND
            else -> BandMode.TEN_BAND
        }
    }

    fun setBandMode(mode: BandMode) {
        defaultPrefs.edit().putString(DolbyConstants.PREF_BAND_MODE, mode.value).apply()
    }

    fun getBassEnhancerEnabled(profile: Int): Boolean {
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_BASS)) return p.getBoolean(DolbyConstants.PREF_BASS, false)
        return try {
            synchronized(effectLock) {
                dolbyEffect?.getDapParameterBool(DsParam.BASS_ENHANCER_ENABLE, profile) ?: false
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting bass enhancer: ${e.message}")
            false
        }
    }

    fun setBassEnhancerEnabled(profile: Int, enabled: Boolean) {
        if (isReleased) return

        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_BASS, enabled).apply()

        try {
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                effect.setDapParameter(DsParam.BASS_ENHANCER_ENABLE, enabled, profile)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting bass enhancer: ${e.message}")
        }
    }

    fun getBassLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
    }

    fun getBassCurve(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
    }

    fun setBassCurve(profile: Int, curve: Int) {
        if (isReleased) return
        
        try {
            val prefs = getProfilePrefs(profile)
            val previousCurve = prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
            val level = prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
            if (previousCurve == curve) return

            prefs.edit().putInt(DolbyConstants.PREF_BASS_CURVE, curve).apply()

            if (level <= 0) return
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                val currentGains = effect.getDapParameter(DsParam.GEQ_BAND_GAINS, profile)
                val modifiedGains = currentGains.copyOf()
                applyBassCurve(modifiedGains, level, previousCurve, -1)
                applyBassCurve(modifiedGains, level, curve, 1)
                effect.setDapParameter(DsParam.GEQ_BAND_GAINS, modifiedGains, profile)

                val gainsString = modifiedGains.joinToString(",")
                prefs.edit().putString(DolbyConstants.PREF_PRESET, gainsString).apply()
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting bass curve: ${e.message}")
            throw e
        }
    }

    private fun applyBassCurve(gains: IntArray, level: Int, curve: Int, direction: Int) {
        val weights = BASS_CURVES.getOrElse(curve) { BASS_CURVES[0] }
        val baseGain = level * BASS_GAIN_MULTIPLIER
        for (i in weights.indices) {
            if (i >= gains.size) break
            val weightedGain = (baseGain * weights[i] * direction).toInt()
            gains[i] = (gains[i] + weightedGain).coerceIn(-150, 150)
        }
    }

    fun setBassLevel(profile: Int, level: Int) {
        if (isReleased) return
        
        DolbyConstants.dlog(TAG, "setBassLevel: profile=$profile level=$level")

        if (level !in 0..100) {
            DolbyConstants.dlog(TAG, "setBassLevel: invalid level $level")
            throw IllegalArgumentException("Bass level must be between 0 and 100")
        }
        
        try {
            val prefs = getProfilePrefs(profile)
            val previousLevel = prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
            
            prefs.edit().putInt(DolbyConstants.PREF_BASS_LEVEL, level).apply()
            
            setBassEnhancerEnabled(profile, level > 0)

            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                val currentGains = effect.getDapParameter(DsParam.GEQ_BAND_GAINS, profile)
                val modifiedGains = currentGains.copyOf()

                val curve = prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
                if (previousLevel > 0) {
                    applyBassCurve(modifiedGains, previousLevel, curve, -1)
                }

                if (level > 0) {
                    applyBassCurve(modifiedGains, level, curve, 1)
                }
                effect.setDapParameter(DsParam.GEQ_BAND_GAINS, modifiedGains, profile)

                val gainsString = modifiedGains.joinToString(",")
                prefs.edit().putString(DolbyConstants.PREF_PRESET, gainsString).apply()
            }
            
            DolbyConstants.dlog(TAG, "setBassLevel: success")
        } catch (e: IllegalArgumentException) {
            DolbyConstants.dlog(TAG, "setBassLevel: validation error - ${e.message}")
            val prefs = getProfilePrefs(profile)
            prefs.edit().putInt(DolbyConstants.PREF_BASS_LEVEL, 0).apply()
            throw e
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "setBassLevel: unexpected error - ${e.message}")
            throw e
        }
    }

    fun getTrebleEnhancerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        return prefs.getBoolean(DolbyConstants.PREF_TREBLE, false)
    }

    fun setTrebleEnhancerEnabled(profile: Int, enabled: Boolean) {
        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_TREBLE, enabled).apply()
    }

    fun getTrebleLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_TREBLE_LEVEL, 0)
    }

    fun setTrebleLevel(profile: Int, level: Int) {
        if (isReleased) return
        
        DolbyConstants.dlog(TAG, "setTrebleLevel: profile=$profile level=$level")

        if (level !in 0..100) {
            DolbyConstants.dlog(TAG, "setTrebleLevel: invalid level $level")
            throw IllegalArgumentException("Treble level must be between 0 and 100")
        }

        try {
            val prefs = getProfilePrefs(profile)
            val previousLevel = prefs.getInt(DolbyConstants.PREF_TREBLE_LEVEL, 0)

            prefs.edit().putInt(DolbyConstants.PREF_TREBLE_LEVEL, level).apply()
            setTrebleEnhancerEnabled(profile, level > 0)

            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                val currentGains = effect.getDapParameter(DsParam.GEQ_BAND_GAINS, profile)
                val modifiedGains = currentGains.copyOf()

                if (previousLevel > 0) {
                    val previousGain = (previousLevel * TREBLE_GAIN_MULTIPLIER).toInt()
                    for (i in 14..19) {
                        if (i < modifiedGains.size) {
                            modifiedGains[i] = (modifiedGains[i] - previousGain).coerceIn(-150, 150)
                        }
                    }
                }

                if (level > 0) {
                    val trebleGain = (level * TREBLE_GAIN_MULTIPLIER).toInt()
                    for (i in 14..19) {
                        if (i < modifiedGains.size) {
                            modifiedGains[i] = (modifiedGains[i] + trebleGain).coerceIn(-150, 150)
                        }
                    }
                }

                effect.setDapParameter(DsParam.GEQ_BAND_GAINS, modifiedGains, profile)

                val gainsString = modifiedGains.joinToString(",")
                prefs.edit().putString(DolbyConstants.PREF_PRESET, gainsString).apply()
            }
            
            DolbyConstants.dlog(TAG, "setTrebleLevel: success")
        } catch (e: IllegalArgumentException) {
            DolbyConstants.dlog(TAG, "setTrebleLevel: validation error - ${e.message}")
            val prefs = getProfilePrefs(profile)
            prefs.edit().putInt(DolbyConstants.PREF_TREBLE_LEVEL, 0).apply()
            throw e
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "setTrebleLevel: unexpected error - ${e.message}")
            throw e
        }
    }

    fun getVolumeLevelerEnabled(profile: Int): Boolean {
        if (!volumeLevelerSupported) return false
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_VOLUME)) return p.getBoolean(DolbyConstants.PREF_VOLUME, true)
        return try {
            synchronized(effectLock) {
                dolbyEffect?.getDapParameterBool(DsParam.VOLUME_LEVELER_ENABLE, profile) ?: false
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting volume leveler: ${e.message}")
            false
        }
    }

    fun setVolumeLevelerEnabled(profile: Int, enabled: Boolean) {
        if (!volumeLevelerSupported || isReleased) return

        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_VOLUME, enabled).apply()

        try {
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                effect.setDapParameter(DsParam.VOLUME_LEVELER_ENABLE, enabled, profile)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting volume leveler: ${e.message}")
        }
    }

    fun getIeqPreset(profile: Int): Int {
        val p = getProfilePrefs(profile)
        p.getString(DolbyConstants.PREF_IEQ, null)?.toIntOrNull()?.let { return it }
        return try {
            synchronized(effectLock) {
                dolbyEffect?.getDapParameterInt(DsParam.IEQ_PRESET, profile) ?: 0
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting IEQ preset: ${e.message}")
            0
        }
    }

    fun setIeqPreset(profile: Int, preset: Int) {
        if (isReleased) return

        getProfilePrefs(profile).edit().putString(DolbyConstants.PREF_IEQ, preset.toString()).apply()

        try {
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                effect.setDapParameter(DsParam.IEQ_PRESET, preset, profile)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting IEQ preset: ${e.message}")
        }
    }

    fun getHeadphoneVirtualizerEnabled(profile: Int): Boolean {
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_HP_VIRTUALIZER)) return p.getBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, false)
        return try {
            synchronized(effectLock) {
                dolbyEffect?.getDapParameterBool(DsParam.HEADPHONE_VIRTUALIZER, profile) ?: false
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting headphone virtualizer: ${e.message}")
            false
        }
    }

    fun setHeadphoneVirtualizerEnabled(profile: Int, enabled: Boolean) {
        if (isReleased) return

        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, enabled).apply()

        try {
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                effect.setDapParameter(DsParam.HEADPHONE_VIRTUALIZER, enabled, profile)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting headphone virtualizer: ${e.message}")
        }
    }

    fun getSpeakerVirtualizerEnabled(profile: Int): Boolean {
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_SPK_VIRTUALIZER)) return p.getBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, false)
        return try {
            synchronized(effectLock) {
                dolbyEffect?.getDapParameterBool(DsParam.SPEAKER_VIRTUALIZER, profile) ?: false
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting speaker virtualizer: ${e.message}")
            false
        }
    }

    fun setSpeakerVirtualizerEnabled(profile: Int, enabled: Boolean) {
        if (isReleased) return

        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, enabled).apply()

        try {
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                effect.setDapParameter(DsParam.SPEAKER_VIRTUALIZER, enabled, profile)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting speaker virtualizer: ${e.message}")
        }
    }

    fun getStereoWideningAmount(profile: Int): Int {
        if (!stereoWideningSupported) return 0
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_STEREO_WIDENING)) return p.getInt(DolbyConstants.PREF_STEREO_WIDENING, 32)
        return try {
            synchronized(effectLock) {
                val effect = dolbyEffect ?: return 32
                val amount = effect.getDapParameterInt(DsParam.STEREO_WIDENING_AMOUNT, profile)
                p.edit().putInt(DolbyConstants.PREF_STEREO_WIDENING, amount).apply()
                amount
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting stereo widening: ${e.message}")
            32
        }
    }

    fun setStereoWideningAmount(profile: Int, amount: Int) {
        if (!stereoWideningSupported || isReleased) return

        getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_STEREO_WIDENING, amount).apply()

        try {
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                effect.setDapParameter(DsParam.STEREO_WIDENING_AMOUNT, amount, profile)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting stereo widening: ${e.message}")
        }
    }

    fun getDialogueEnhancerEnabled(profile: Int): Boolean {
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_DIALOGUE)) return p.getBoolean(DolbyConstants.PREF_DIALOGUE, false)
        return try {
            synchronized(effectLock) {
                dolbyEffect?.getDapParameterBool(DsParam.DIALOGUE_ENHANCER_ENABLE, profile) ?: false
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting dialogue enhancer: ${e.message}")
            false
        }
    }

    fun setDialogueEnhancerEnabled(profile: Int, enabled: Boolean) {
        if (isReleased) return

        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_DIALOGUE, enabled).apply()

        try {
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                effect.setDapParameter(DsParam.DIALOGUE_ENHANCER_ENABLE, enabled, profile)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting dialogue enhancer: ${e.message}")
        }
    }

    fun getDialogueEnhancerAmount(profile: Int): Int {
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_DIALOGUE_AMOUNT)) return p.getInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, 6)
        return try {
            synchronized(effectLock) {
                dolbyEffect?.getDapParameterInt(DsParam.DIALOGUE_ENHANCER_AMOUNT, profile) ?: 6
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting dialogue enhancer amount: ${e.message}")
            6
        }
    }

    fun setDialogueEnhancerAmount(profile: Int, amount: Int) {
        if (isReleased) return

        getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, amount).apply()

        try {
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                effect.setDapParameter(DsParam.DIALOGUE_ENHANCER_AMOUNT, amount, profile)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting dialogue enhancer amount: ${e.message}")
        }
    }

    private fun readGainsFromEffectOrPrefs(profile: Int): IntArray {
        val saved = getProfilePrefs(profile).getString(DolbyConstants.PREF_PRESET, null)
            ?.split(",")
            ?.mapNotNull { it.toIntOrNull() }
            ?.toIntArray()
            ?.takeIf { it.size == 20 }
        synchronized(effectLock) {
            val effect = dolbyEffect
            if (effect != null) {
                return effect.getDapParameter(DsParam.GEQ_BAND_GAINS, profile)
            }
        }
        return saved ?: IntArray(20)
    }

    fun getEqualizerGains(profile: Int, bandMode: BandMode): List<BandGain> {
        return try {
            val gains = readGainsFromEffectOrPrefs(profile)
            deserializeGains(gains, bandMode)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting equalizer gains: ${e.message}")
            val frequencies = when (bandMode) {
                BandMode.TEN_BAND -> BAND_FREQUENCIES_10
                BandMode.FIFTEEN_BAND -> BAND_FREQUENCIES_15
                BandMode.TWENTY_BAND -> BAND_FREQUENCIES_20
            }
            frequencies.map { BandGain(frequency = it, gain = 0) }
        }
    }

    fun setEqualizerGains(profile: Int, bandGains: List<BandGain>, bandMode: BandMode) {
        if (isReleased) return

        val gains = serializeGains(bandGains, bandMode)
        val gainsString = gains.joinToString(",")
        getProfilePrefs(profile).edit().putString(DolbyConstants.PREF_PRESET, gainsString).apply()

        try {
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                effect.setDapParameter(DsParam.GEQ_BAND_GAINS, gains, profile)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting equalizer gains: ${e.message}")
        }
    }

    fun getPresetName(profile: Int): String {
        return try {
            val gains = readGainsFromEffectOrPrefs(profile)
            
            val tenBandGains = gains.filterIndexed { index, _ -> index % 2 == 0 }
            val currentGainsString = tenBandGains.joinToString(",")
            
            val presetValues = context.resources.getStringArray(R.array.dolby_preset_values)
            val presetNames = context.resources.getStringArray(R.array.dolby_preset_entries)
            
            presetValues.forEachIndexed { index, preset ->
                if (BandMode.values().any {
                        gainsMatch(convertTo10Band(projectToBandMode(preset, it)), currentGainsString)
                    }) {
                    return presetNames[index]
                }
            }
            
            presetsPrefs.all.forEach { (name, value) ->
                val presetTenBand = convertTo10Band(value.toString())
                if (gainsMatch(presetTenBand, currentGainsString)) {
                    return name
                }
            }
            
            context.getString(R.string.dolby_preset_custom)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting preset name: ${e.message}")
            context.getString(R.string.dolby_preset_custom)
        }
    }

    private fun projectToBandMode(gainsString: String, bandMode: BandMode): String {
        val gains = gainsString.split(",").map { it.trim().toIntOrNull() ?: 0 }.toIntArray()
        return serializeGains(deserializeGains(gains, bandMode), bandMode).joinToString(",")
    }

    private fun convertTo10Band(gainsString: String): String {
        val gains = gainsString.split(",").map { it.trim().toIntOrNull() ?: 0 }
        
        if (gains.size == 10) {
            return gains.joinToString(",")
        }
        
        if (gains.size == 20) {
            val tenBand = gains.filterIndexed { index, _ -> index % 2 == 0 }
            return tenBand.joinToString(",")
        }
        
        return gainsString
    }

    private fun gainsMatch(gains1: String, gains2: String): Boolean {
        val g1 = gains1.split(",").map { it.trim().toIntOrNull() ?: 0 }
        val g2 = gains2.split(",").map { it.trim().toIntOrNull() ?: 0 }
        
        if (g1.size != g2.size) return false
        
        return g1.zip(g2).all { (a, b) -> kotlin.math.abs(a - b) <= 1 }
    }

    fun getUserPresets(): List<EqualizerPreset> {
        synchronized(presetCacheLock) {
            cachedPresets?.let { return it }
            
            val bandMode = getBandMode()
            val presets = presetsPrefs.all.mapNotNull { (name, value) ->
                try {
                    val valueStr = value as? String ?: return@mapNotNull null
                    parsePreset(name, valueStr)
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error parsing preset $name: ${e.message}")
                    null
                }
            }
            
            cachedPresets = presets
            return presets
        }
    }

    private fun parsePreset(name: String, valueStr: String): EqualizerPreset? {
        return try {
            if (valueStr.contains("|")) {
                val parts = valueStr.split("|")
                val presetBandMode = BandMode.fromValue(parts[1])
                val gains = parts[0].split(",").map { it.toInt() }.toIntArray()
                EqualizerPreset(
                    name = name,
                    bandGains = deserializeGains(gains, presetBandMode),
                    isUserDefined = true,
                    bandMode = presetBandMode
                )
            } else {
                val gains = valueStr.split(",").map { it.toInt() }.toIntArray()
                EqualizerPreset(
                    name = name,
                    bandGains = deserializeGains(gains, BandMode.TEN_BAND),
                    isUserDefined = true,
                    bandMode = BandMode.TEN_BAND
                )
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error parsing preset value: ${e.message}")
            null
        }
    }

    fun addUserPreset(name: String, bandGains: List<BandGain>, bandMode: BandMode) {
        try {
            val gains = serializeGains(bandGains, bandMode).joinToString(",")
            val value = "$gains|${bandMode.value}"
            presetsPrefs.edit().putString(name, value).apply()
            
            synchronized(presetCacheLock) {
                cachedPresets = null
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error adding user preset: ${e.message}")
        }
    }

    fun deleteUserPreset(name: String) {
        try {
            presetsPrefs.edit().remove(name).apply()
            
            synchronized(presetCacheLock) {
                cachedPresets = null
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error deleting user preset: ${e.message}")
        }
    }

    fun resetProfile(profile: Int) {
        if (isReleased) return

        context.deleteSharedPreferences("profile_$profile")

        try {
            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                effect.resetProfileSpecificSettings(profile)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error resetting profile: ${e.message}")
        }
    }

    fun resetAllProfiles() {
        if (isReleased) return
        
        try {
            synchronized(effectLock) {
                checkEffect()
            }
            context.resources.getStringArray(R.array.dolby_profile_values)
                .map { it.toInt() }
                .forEach { resetProfile(it) }
            setCurrentProfile(0)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error resetting all profiles: ${e.message}")
        }
    }

    private fun deserializeGains(gains: IntArray, bandMode: BandMode): List<BandGain> {
        val frequencies = when (bandMode) {
            BandMode.TEN_BAND -> BAND_FREQUENCIES_10
            BandMode.FIFTEEN_BAND -> BAND_FREQUENCIES_15
            BandMode.TWENTY_BAND -> BAND_FREQUENCIES_20
        }
        
        val indices = when (bandMode) {
            BandMode.TEN_BAND -> TEN_BAND_INDICES
            BandMode.FIFTEEN_BAND -> FIFTEEN_BAND_INDICES
            BandMode.TWENTY_BAND -> (0..19).toList()
        }
        
        return frequencies.mapIndexed { index, freq ->
            val gainIndex = indices.getOrNull(index) ?: index
            BandGain(frequency = freq, gain = gains.getOrElse(gainIndex) { 0 })
        }
    }

    private fun serializeGains(bandGains: List<BandGain>, bandMode: BandMode): IntArray {
        val result = IntArray(20) { 0 }
        
        when (bandMode) {
            BandMode.TEN_BAND -> {
                TEN_BAND_INDICES.forEachIndexed { index, targetIndex ->
                    if (index < bandGains.size && targetIndex < 20) {
                        result[targetIndex] = bandGains[index].gain
                    }
                }
                for (i in 0 until 19 step 2) {
                    if (i + 2 < 20) {
                        result[i + 1] = (result[i] + result[i + 2]) / 2
                    }
                }   
                result[19] = result[18]
            }
            BandMode.FIFTEEN_BAND -> {
                FIFTEEN_BAND_INDICES.forEachIndexed { index, targetIndex ->
                    if (index < bandGains.size && targetIndex < 20) {
                        result[targetIndex] = bandGains[index].gain
                    }
                }
                val missing = (0..19).filter { it !in FIFTEEN_BAND_INDICES }
                missing.forEach { idx ->
                    val prev = FIFTEEN_BAND_INDICES.filter { it < idx }.maxOrNull() ?: 0
                    val next = FIFTEEN_BAND_INDICES.filter { it > idx }.minOrNull() ?: 19
                    
                    if (prev < idx && next > idx && prev < 20 && next < 20) {
                        val prevValue = result[prev]
                        val nextValue = result[next]
                        val ratio = (idx - prev).toFloat() / (next - prev)
                        result[idx] = (prevValue + ratio * (nextValue - prevValue)).toInt()
                    } else if (prev < 20) {
                        result[idx] = result[prev]
                    }
                }
            }
            BandMode.TWENTY_BAND -> {
                bandGains.forEachIndexed { index, bandGain ->
                    if (index < 20) {
                        result[index] = bandGain.gain
                    }
                }
            }
        }
        
        return result
    }

    fun getMidEnhancerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        return prefs.getBoolean(DolbyConstants.PREF_MID, false)
    }

    fun setMidEnhancerEnabled(profile: Int, enabled: Boolean) {
        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_MID, enabled).apply()
    }

    fun getMidLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_MID_LEVEL, 0)
    }

    fun setMidLevel(profile: Int, level: Int) {
        if (isReleased) return
        
        DolbyConstants.dlog(TAG, "setMidLevel: profile=$profile level=$level")

        if (level !in 0..100) {
            DolbyConstants.dlog(TAG, "setMidLevel: invalid level $level")
            throw IllegalArgumentException("Mid level must be between 0 and 100")
        }

        try {
            val prefs = getProfilePrefs(profile)
            val previousLevel = prefs.getInt(DolbyConstants.PREF_MID_LEVEL, 0)

            prefs.edit().putInt(DolbyConstants.PREF_MID_LEVEL, level).apply()
            setMidEnhancerEnabled(profile, level > 0)

            synchronized(effectLock) {
                val effect = checkEffect() ?: return
                val currentGains = effect.getDapParameter(DsParam.GEQ_BAND_GAINS, profile)
                val modifiedGains = currentGains.copyOf()

                if (previousLevel > 0) {
                    val previousGain = (previousLevel * MID_GAIN_MULTIPLIER).toInt()
                    for (i in 5..13) {
                        if (i < modifiedGains.size) {
                            modifiedGains[i] = (modifiedGains[i] - previousGain).coerceIn(-150, 150)
                        }
                    }
                }

                if (level > 0) {
                    val midGain = (level * MID_GAIN_MULTIPLIER).toInt()
                    for (i in 5..13) {
                        if (i < modifiedGains.size) {
                            modifiedGains[i] = (modifiedGains[i] + midGain).coerceIn(-150, 150)
                        }
                    }
                }

                effect.setDapParameter(DsParam.GEQ_BAND_GAINS, modifiedGains, profile)

                val gainsString = modifiedGains.joinToString(",")
                prefs.edit().putString(DolbyConstants.PREF_PRESET, gainsString).apply()
            }
            
            DolbyConstants.dlog(TAG, "setMidLevel: success")
        } catch (e: IllegalArgumentException) {
            DolbyConstants.dlog(TAG, "setMidLevel: validation error - ${e.message}")
            val prefs = getProfilePrefs(profile)
            prefs.edit().putInt(DolbyConstants.PREF_MID_LEVEL, 0).apply()
            throw e
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "setMidLevel: unexpected error - ${e.message}")
            throw e
        }
    }
    
    private fun release() {
        synchronized(effectLock) {
            if (!isReleased) {
                DolbyConstants.dlog(TAG, "Releasing repository resources")
                isReleased = true
                if (activeRepositoryCount > 0) {
                    activeRepositoryCount--
                }
                if (activeRepositoryCount == 0) {
                    releaseEffectLocked()
                }
            }
        }
    }
    
    override fun close() {
        release()
    }

    companion object {
        private const val TAG = "DolbyRepository"
        private const val EFFECT_PRIORITY = 100

        @Volatile
        private var communicationBypassForced = false

        private val sharedEffectLock = Any()
        private var sharedEffect: DolbyAudioEffect? = null
        private var activeRepositoryCount = 0
        
        private const val BASS_GAIN_MULTIPLIER = 1.4f
        private const val MID_GAIN_MULTIPLIER = 1.3f
        private const val TREBLE_GAIN_MULTIPLIER = 1.5f
        
        private val ATTRIBUTES_MEDIA = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build()

        val BAND_FREQUENCIES_20 = listOf(
            47, 141, 234, 328, 469, 656, 844, 1031, 1313, 1688,
            2250, 3000, 3750, 4688, 5813, 7125, 9000, 11250, 13875, 19688
        )

        internal val TEN_BAND_INDICES = listOf(0, 2, 4, 6, 8, 10, 12, 14, 16, 18)

        internal val FIFTEEN_BAND_INDICES = listOf(0, 1, 2, 3, 4, 5, 6, 8, 11, 12, 14, 15, 17, 18, 19)

        val BAND_FREQUENCIES_10 = TEN_BAND_INDICES.map { BAND_FREQUENCIES_20[it] }

        val BAND_FREQUENCIES_15 = FIFTEEN_BAND_INDICES.map { BAND_FREQUENCIES_20[it] }
        
        private val BASS_CURVES = listOf(
            floatArrayOf(
                1.00f, 1.00f, 0.95f, 0.90f, 0.80f, 0.70f, 0.55f, 0.40f, 0.25f, 0.15f,
                0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f
            ),
            floatArrayOf(
                1.20f, 1.15f, 1.05f, 0.90f, 0.70f, 0.55f, 0.40f, 0.25f, 0.10f, 0.05f,
                0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f
            ),
            floatArrayOf(
                0.90f, 0.95f, 1.00f, 1.00f, 0.90f, 0.75f, 0.60f, 0.45f, 0.30f, 0.20f,
                0.10f, 0.05f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f
            )
        )
    }
}
