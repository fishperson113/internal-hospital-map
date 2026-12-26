package com.example

import android.app.Application
import com.example.di.DefaultAppContainer

class MapApplication : Application() {

    lateinit var container: DefaultAppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = DefaultAppContainer(this)
    }
}
