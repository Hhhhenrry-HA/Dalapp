package com.henry.dalapp

import android.app.Application
import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.mobile.openPhoneHome

class DalappApplication : Application() {
    val resident by lazy { AndroidResident { openPhoneHome(this) } }
    internal val tasks by lazy { TaskSystem(this, resident) }
    internal val updates by lazy { com.henry.dalapp.mobile.AndroidUpdates(this) }
}
