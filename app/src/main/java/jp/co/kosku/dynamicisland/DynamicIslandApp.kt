package jp.co.kosku.dynamicisland

import android.app.Application

/**
 * Application entry point. Keeps a lightweight, process-wide container for the
 * overlay state that both [jp.co.kosku.dynamicisland.service.IslandNotificationService]
 * and [jp.co.kosku.dynamicisland.service.IslandOverlayService] share.
 */
class DynamicIslandApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
