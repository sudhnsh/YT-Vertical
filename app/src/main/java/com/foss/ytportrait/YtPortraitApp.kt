package com.foss.ytportrait

import android.app.Application
import com.foss.ytportrait.data.NewPipeRepository
import com.foss.ytportrait.device.DeviceCapabilityProfiler
import com.foss.ytportrait.device.DeviceProfile

class YtPortraitApp : Application() {
    lateinit var deviceProfile: DeviceProfile
        private set

    override fun onCreate() {
        super.onCreate()
        NewPipeRepository.ensureInitialized()
        deviceProfile = DeviceCapabilityProfiler(this).profile()
    }
}
