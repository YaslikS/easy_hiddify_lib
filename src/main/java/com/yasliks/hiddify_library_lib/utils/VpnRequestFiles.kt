package com.yasliks.hiddify_library_lib.utils

import android.content.Context
import com.yasliks.hiddify_library_lib.model.VpnStartRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class VpnRequestFiles(context: Context) {
    private val directory = File(context.noBackupFilesDir, "hiddify-vpn-requests")

    fun write(request: VpnStartRequest): String {
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val cutoff = System.currentTimeMillis() - EXPIRATION_MILLIS
        directory.listFiles()?.forEach { file ->
            if (FILE_NAME.matches(file.name) && file.lastModified() < cutoff) file.delete()
        }

        val file = File.createTempFile("request-", ".json", directory)
        try {
            file.writeText(JSONObject().apply {
                put("config", request.config)
                put("serverName", request.serverName)
                put("icon", request.icon)
                put("serverId", request.serverId)
                put("apps", JSONArray(request.apps))
                put("splitTunnelingEnabled", request.isSplitTunnelingEnabled)
                put("disconnectText", request.disconnectText)
                put("settings", request.settings)
                put("callerPid", request.callerPid)
            }.toString())
            return file.name
        } catch (error: Throwable) {
            file.delete()
            throw error
        }
    }

    fun take(token: String): VpnStartRequest {
        val file = requestFile(token = token)
        val json = try {
            JSONObject(file.readText())
        } finally {
            file.delete()
        }
        val apps = json.getJSONArray("apps")
        return VpnStartRequest(
            config = json.getString("config"),
            serverName = json.getString("serverName"),
            icon = json.getInt("icon"),
            serverId = json.getInt("serverId"),
            apps = List(size = apps.length(), init = apps::getString),
            isSplitTunnelingEnabled = json.getBoolean("splitTunnelingEnabled"),
            disconnectText = json.getString("disconnectText"),
            settings = json.getJSONObject("settings"),
            callerPid = json.getInt("callerPid"),
        )
    }

    fun discard(token: String) {
        requestFile(token = token).delete()
    }

    private fun requestFile(token: String): File {
        require(FILE_NAME.matches(token)) { "Invalid VPN request token." }
        return File(directory, token)
    }

    private companion object {
        val FILE_NAME = Regex("request-[A-Za-z0-9_-]+\\.json")
        const val EXPIRATION_MILLIS = 24 * 60 * 60 * 1000L
    }
}
