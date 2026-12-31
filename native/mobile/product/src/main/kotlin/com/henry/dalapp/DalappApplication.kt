package com.henry.dalapp

import android.app.Application
import com.henry.dalapp.mobile.AndroidResident

class DalappApplication : Application() {
    internal val handover by lazy { com.henry.dalapp.mobile.Upgrade37(this) }
    val resident by lazy { AndroidResident(handover::open) }
    internal val tasks by lazy { TaskSystem(this, resident) }
    internal val updates by lazy { com.henry.dalapp.mobile.AndroidUpdates(this) }
}
