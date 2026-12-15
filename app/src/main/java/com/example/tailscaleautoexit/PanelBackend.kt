package com.example.tailscaleautoexit

import org.json.JSONObject
import java.io.InputStream

interface PanelBackend {
    fun getPin(): String
    fun getPanelHtml(): String
    fun getStatusJson(): JSONObject
    fun handleExitNode(body: JSONObject): Pair<Int, JSONObject>
    fun handleChargeAlert(body: JSONObject): Pair<Int, JSONObject>
    fun handleRing(body: JSONObject): Pair<Int, JSONObject>
    fun handleClipboard(body: JSONObject): Pair<Int, JSONObject>
    fun handleFileDrop(
        filename: String?,
        contentType: String?,
        stream: InputStream,
        contentLength: Long
    ): Pair<Int, JSONObject>
    fun handleNotify(body: JSONObject): Pair<Int, JSONObject>
    fun handleVolume(body: JSONObject): Pair<Int, JSONObject>
    fun handleMedia(body: JSONObject): Pair<Int, JSONObject>
    fun handleRinger(body: JSONObject): Pair<Int, JSONObject>
    fun handleTermuxSsh(body: JSONObject): Pair<Int, JSONObject>
}
