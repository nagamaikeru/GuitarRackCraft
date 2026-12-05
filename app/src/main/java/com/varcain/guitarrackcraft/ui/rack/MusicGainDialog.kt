// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.ui.rack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.varcain.guitarrackcraft.engine.MusicControls
import java.util.Locale

internal fun peakDbfs(peak: Float): String =
    if(peak>0 && peak.isFinite()) String.format(Locale.ROOT,"%.1f dBFS",20*kotlin.math.log10(peak))
    else "−∞ dBFS"

@Composable
internal fun MusicGainDialog(onDismiss: ()->Unit,resetClipping: ()->Unit) {
    val context=LocalContext.current
    val gains by MusicControls.gains.collectAsState()
    AlertDialog(
        onDismissRequest=onDismiss,
        title={ Text("Playback gain") },
        text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                GainControl("Input Gain",gains.input) { MusicControls.setGain(context,true,it) }
                GainControl("Output Gain",gains.output) { MusicControls.setGain(context,false,it) }
                TextButton(onClick=resetClipping) { Text("Reset clipping indicators") }
            }
        },
        confirmButton={ TextButton(onClick=onDismiss) { Text("Done") } }
    )
}

@Composable
private fun GainControl(name: String,value: Float,change: (Float)->Unit) {
    fun number(v: Float)=String.format(Locale.ROOT,"%.1f",v)
    var draft by remember { mutableStateOf(number(value)) }
    var invalid by remember { mutableStateOf(false) }
    LaunchedEffect(value) { draft=number(value); invalid=false }
    Column {
        Text("$name · ${number(value)} dB")
        Slider(value=value,onValueChange={ change(MusicControls.gainValue(it)) },valueRange=-30f..12f,steps=83)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            listOf(-12f,-6f,-3f,0f).forEach { db ->
                TextButton(modifier=Modifier.weight(1f),onClick={ change(db) }) { Text(db.toInt().toString()) }
            }
        }
        Row(Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value=draft,onValueChange={ draft=it; invalid=false },
                modifier=Modifier.weight(1f), label={ Text("dB") },singleLine=true,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),
                isError=invalid
            )
            TextButton(onClick={
                val v=draft.replace(',','.').toFloatOrNull()
                invalid=v==null || !v.isFinite() || v !in -30f..12f
                if(!invalid && v!=null) {
                    val rounded=MusicControls.gainValue(v)
                    draft=number(rounded); change(rounded)
                }
            }) { Text("Set") }
            TextButton(onClick={ draft="0.0"; invalid=false; change(0f) }) { Text("Reset") }
        }
        if(invalid) Text("Enter −30 to +12 dB")
    }
}
