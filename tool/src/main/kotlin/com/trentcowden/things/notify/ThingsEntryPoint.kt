package com.trentcowden.things.notify

import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightAlert
import com.thelightphone.sdk.LightEntryPoint

@EntryPoint
object ThingsEntryPoint : LightEntryPoint {
    /** A Things reminder went off: show it until the user dismisses it (see [Notices.dismiss]). */
    override suspend fun onAlert(alert: LightAlert): Boolean {
        Notices.arrived(alert)
        return false // kept, so a reboot before it's dismissed shows it again
    }
}
