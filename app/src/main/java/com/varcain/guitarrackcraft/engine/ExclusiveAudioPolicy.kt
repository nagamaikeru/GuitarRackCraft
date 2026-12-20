// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.Context
import android.content.pm.ApplicationInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.os.Build
import android.os.Process

/**
 * A UID-scoped output route, not a global capture mix. Reference design:
 * Loundess-PEQ-RootlessJamesDSP LoopbackAudioPolicy and AOSP AudioPolicy.
 * No privileged-capture override, root, hidden-API exemption or capture-policy mutation.
 * Use a genuine shell package context only while executing as shell.
 */
internal class ExclusiveAudioPolicy(private val context: Context, private val uid: Int) : AutoCloseable {
    private val manager=context.getSystemService(AudioManager::class.java)
    private val policyType=Class.forName("android.media.audiopolicy.AudioPolicy")
    private var registered: Any?=null
    private var record: AudioRecord?=null
    private val getUid=AudioPlaybackConfiguration::class.java.getMethod("getClientUid")
    private val getRate=runCatching { AudioPlaybackConfiguration::class.java.getMethod("getSampleRate") }.getOrNull()
    var reportedSourceRates="unknown"
        private set
    private val usages=setOf(AudioAttributes.USAGE_MEDIA,AudioAttributes.USAGE_GAME,AudioAttributes.USAGE_UNKNOWN)

    fun sourceAllowed(pkg: String): Boolean {
        val info=context.packageManager.getApplicationInfo(pkg,0)
        return info.uid==uid && (ApplicationInfo::class.java
            .getMethod("isAudioPlaybackCaptureAllowed").invoke(info) as Boolean)
    }

    // The privileged playback-config snapshot includes effective capture policy.
    // Reject unknown/anonymized identity and any matching player which disallows capture.
    fun permittedActiveCount(): Int {
        val configs=manager.activePlaybackConfigurations
        var count=0
        val rates=sortedSetOf<Int>()
        for(c in configs) {
            val owner=getUid.invoke(c) as Int
            check(owner>=0) { "Playback identity unavailable" }
            if(owner!=uid || c.audioAttributes.usage !in usages) continue
            check(c.audioAttributes.allowedCapturePolicy==AudioAttributes.ALLOW_CAPTURE_BY_ALL) {
                "Selected player does not permit capture"
            }
            count++
            val rate=runCatching { getRate?.invoke(c) as? Int }.getOrNull()
            if(rate!=null && rate>0) rates.add(rate)
        }
        reportedSourceRates=if(rates.isEmpty()) "unknown" else rates.joinToString(",")
        return count
    }

    fun open(format: CaptureFormats.Format, stage: (String)->Unit): AudioRecord {
        check(registered==null)
        stage("buffer preflight")
        val minBytes=AudioRecord.getMinBufferSize(format.rate,AudioFormat.CHANNEL_IN_STEREO,format.encoding)
        stage("buffer preflight result=$minBytes")
        check(minBytes>0) { "loopback_buffer_unsupported" }
        stage("record permission preflight")
        val granted=android.content.pm.PackageManager.PERMISSION_GRANTED
        for(permission in listOf("android.permission.RECORD_AUDIO","android.permission.CAPTURE_AUDIO_OUTPUT")) {
            val allowed=context.checkSelfPermission(permission)==granted
            stage("record permission ${permission.substringAfterLast('.')} granted=$allowed")
            check(allowed) { "loopback_record_permission_missing" }
        }
        stage("mixing rule")
        val ruleType=Class.forName("android.media.audiopolicy.AudioMixingRule")
        val builderType=Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val builder=builderType.getConstructor().newInstance()
        val uidRule=ruleType.getField("RULE_MATCH_UID").getInt(null)
        val usageRule=ruleType.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
        builderType.getMethod("addMixRule",Int::class.javaPrimitiveType,Any::class.java)
            .invoke(builder,uidRule,uid)
        for(usage in usages)
            builderType.getMethod("addRule",AudioAttributes::class.java,Int::class.javaPrimitiveType)
                .invoke(builder,AudioAttributes.Builder().setUsage(usage).build(),usageRule)
        val rule=builderType.getMethod("build").invoke(builder)
        stage("audio mix")
        val mixType=Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilderType=Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mixBuilder=mixBuilderType.getConstructor(ruleType).newInstance(rule)
        val outFormat=AudioFormat.Builder().setSampleRate(format.rate)
            .setEncoding(format.encoding).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        mixBuilderType.getMethod("setFormat",AudioFormat::class.java).invoke(mixBuilder,outFormat)
        mixBuilderType.getMethod("setRouteFlags",Int::class.javaPrimitiveType)
            .invoke(mixBuilder,mixType.getField("ROUTE_FLAG_LOOP_BACK").getInt(null))
        val mix=requireNotNull(mixBuilderType.getMethod("build").invoke(mixBuilder))
        stage("policy builder")
        val policyBuilderType=Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val pb=policyBuilderType.getConstructor(Context::class.java).newInstance(context)
        policyBuilderType.getMethod("addMix",mixType).invoke(pb,mix)
        val p=requireNotNull(policyBuilderType.getMethod("build").invoke(pb))
        stage("registerAudioPolicy")
        val result=manager.javaClass.getMethod("registerAudioPolicy",policyType).invoke(manager,p) as Int
        // Ownership is recorded before any callback that could throw.
        if(result==0) registered=p
        stage("registerAudioPolicy result=$result")
        check(result==0) { "loopback_policy_registration_failed" }
        // AOSP's createAudioRecordSink uses a constructor whose implicit context
        // is ActivityThread.currentApplication(), not the context of AudioPolicy.
        // Use the verified, genuine shell context explicitly instead. The address
        // is the registration of this exact selected-UID mix; never use a global
        // or default submix address, and never change source capture policy.
        stage("resolve registered mix address")
        val address=mixType.getMethod("getRegistration").invoke(mix) as? String
            ?: error("loopback_registered_address_missing")
        check(address.isNotBlank()) { "loopback_registered_address_missing" }
        val sourceType=Class.forName("android.media.MediaRecorder\$AudioSource")
        val source=sourceType.getField("REMOTE_SUBMIX").getInt(null)
        val ab=AudioAttributes.Builder()
        val attributesType=AudioAttributes.Builder::class.java
        attributesType.getMethod("setInternalCapturePreset",Int::class.javaPrimitiveType).invoke(ab,source)
        attributesType.getMethod("addTag",String::class.java).invoke(ab,"addr=$address")
        val inputFormat=AudioFormat.Builder().setSampleRate(format.rate)
            .setEncoding(format.encoding).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        stage("createAudioRecord explicit verified context")
        val rb=AudioRecord.Builder().setContext(context).setAudioFormat(inputFormat)
            .setBufferSizeInBytes(minBytes)
        AudioRecord.Builder::class.java.getMethod("setAudioAttributes",AudioAttributes::class.java)
            .invoke(rb,ab.build())
        val r=rb.build()
        record=r
        stage("sink state=${r.state} rate=${r.sampleRate} channels=${r.channelCount} encoding=${r.audioFormat}")
        check(r.state==AudioRecord.STATE_INITIALIZED && r.sampleRate==format.rate &&
            r.channelCount==2 && r.audioFormat==format.encoding) { "loopback_sink_format_mismatch" }
        stage("sink validated")
        // The service's finally block owns all cleanup, including on failure.
        return r
    }
    override fun close() {
        record?.let { r -> runCatching { r.stop() }; runCatching { r.release() } }
        record=null
        val p=registered
        if(p!=null) manager.javaClass.getMethod("unregisterAudioPolicy",policyType).invoke(manager,p)
        registered=null
    }
    companion object {
        fun shellContext(context: Context, state: (String)->Unit): Context {
            check(Build.VERSION.SDK_INT>=31 && Process.myUid()==2000) { "shell_process_identity" }
            val name="com.android.shell"
            val permission="android.permission.MODIFY_AUDIO_ROUTING"
            val granted=android.content.pm.PackageManager.PERMISSION_GRANTED
            val info=context.packageManager.getApplicationInfo(name,0)
            check(info.uid==Process.myUid()) { "shell_package_uid" }
            check(context.checkPermission(permission,Process.myPid(),Process.myUid())==granted &&
                context.packageManager.checkPermission(permission,name)==granted) { "shell_routing_permission" }
            state("shell preflight: process and routing permission verified")
            fun matches(c: Context): Boolean = LoopbackProtocol.shellIdentity(
                Process.myUid(),c.applicationInfo.uid,c.attributionSource.uid,c.attributionSource.packageName)
            val derived=context.createPackageContext(name,0)
            val shell=if(matches(derived)) {
                state("shell context: derived identity verified")
                derived
            } else {
                // ContextImpl.createPackageContext inherits mOpPackageName from its
                // container. Construct an independent context for the actual process
                // UID's installed package, not a forged AttributionSource.
                state("shell context: derived attribution mismatch; trying independent context")
                val activityThread=Class.forName("android.app.ActivityThread")
                val thread=activityThread.getMethod("currentActivityThread").invoke(null)
                    ?: error("shell_activity_thread_missing")
                val compatibility=Class.forName("android.content.res.CompatibilityInfo")
                val defaultCompatibility=compatibility.getField("DEFAULT_COMPATIBILITY_INFO").get(null)
                val loaded=activityThread.getMethod("getPackageInfo",ApplicationInfo::class.java,
                    compatibility,Int::class.javaPrimitiveType)
                    .invoke(thread,info,defaultCompatibility,0)
                    ?: error("shell_loaded_package_missing")
                val factory=Class.forName("android.app.ContextImpl").getDeclaredMethod(
                    "createAppContext",activityThread,Class.forName("android.app.LoadedApk"))
                factory.isAccessible=true
                (factory.invoke(null,thread,loaded) as? Context) ?: error("shell_independent_context_missing")
            }
            check(matches(shell)) { "shell_attribution_mismatch" }
            check(shell.checkSelfPermission(permission)==granted) { "shell_context_permission" }
            state("shell context: final identity and permission verified")
            return shell
        }
    }
}
