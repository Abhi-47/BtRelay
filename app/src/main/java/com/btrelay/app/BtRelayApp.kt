package com.btrelay.app

import android.app.Application

class BtRelayApp : Application() {
    lateinit var controller: RelayController
        private set

    override fun onCreate() {
        super.onCreate()
        controller = RelayController(this)
        controller.initialize()
    }
}
