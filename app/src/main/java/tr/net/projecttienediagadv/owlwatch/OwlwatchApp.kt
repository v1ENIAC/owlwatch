package tr.net.projecttienediagadv.owlwatch

import android.app.Application
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities

class OwlwatchApp : Application() {

    val deviceCapabilities: DeviceCapabilities by lazy {
        DeviceCapabilities(applicationContext)
    }

    override fun onCreate() {
        super.onCreate()
    }
}
