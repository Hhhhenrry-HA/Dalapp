package com.henry.dalapp

import android.app.Application
import com.henry.dalapp.mobile.AndroidResident

class DalappApplication : Application() {
    val resident by lazy { AndroidResident(this) }
    internal val tasks by lazy { TaskSystem(this, resident) }
}
