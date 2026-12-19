// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

internal object MusicRoutes {
    @Volatile var selectedKey: String?=null
    @Volatile var selectedId=0
    fun key(d: AudioDeviceInfo): String {
        val address=if(Build.VERSION.SDK_INT>=28) runCatching { d.address }.getOrNull().orEmpty() else ""
        return "${d.type}|${d.productName}|$address"
    }
    fun isPrivate(d: AudioDeviceInfo)=d.type in listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,AudioDeviceInfo.TYPE_WIRED_HEADSET,AudioDeviceInfo.TYPE_USB_DEVICE)
    fun find(ctx: Context, restore: Boolean=false): AudioDeviceInfo? {
        val outputs=ctx.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        if(restore && selectedKey!=null) return outputs.firstOrNull { key(it)==selectedKey }
        val prefs=ctx.getSharedPreferences("music",0)
        val configured=AudioSettingsManager.getOutputDeviceId(ctx)
        val selected=outputs.firstOrNull { it.id==configured }
        if(selected!=null && (isPrivate(selected) || prefs.getBoolean("speaker",false))) return selected
        return outputs.firstOrNull(::isPrivate) ?: outputs.firstOrNull {
            prefs.getBoolean("speaker",false) && it.type==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }
    fun bind(d: AudioDeviceInfo) { selectedId=d.id; selectedKey=key(d) }
}
