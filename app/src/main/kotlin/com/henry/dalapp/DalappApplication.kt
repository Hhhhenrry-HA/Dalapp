package com.henry.dalapp

import android.app.Application
import com.henry.dalapp.di.AppGraph
import dev.zacsweers.metro.createGraphFactory

class DalappApplication : Application() {

    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        com.henry.dalapp.network.NetworkManager.initialize(this)
        graph = createGraphFactory<AppGraph.Factory>().create(this)
        // Clear stale foreground-operation notices even on a notification-only cold start.
        graph.generationHost
    }
}
