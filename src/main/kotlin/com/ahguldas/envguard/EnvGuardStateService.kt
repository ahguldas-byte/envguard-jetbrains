package com.ahguldas.envguard

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Service(Service.Level.APP)
@State(name = "EnvGuardSettings", storages = [Storage("envguard_settings.xml")])
class EnvGuardStateService : PersistentStateComponent<EnvGuardStateService.State> {
    data class State(
        var maskEnabled: Boolean = true,
        var proActive: Boolean = false,
        var licenseKey: String = ""
    )

    private var myState = State()

    override fun getState(): State = myState
    override fun loadState(state: State) { myState = state }

    fun isMaskEnabled(): Boolean = myState.maskEnabled
    fun toggleMask(): Boolean {
        myState.maskEnabled = !myState.maskEnabled
        return myState.maskEnabled
    }

    fun isPro(): Boolean = myState.proActive && myState.licenseKey.isNotBlank()

    fun deactivatePro() {
        myState.proActive = false
        myState.licenseKey = ""
    }

    fun validateAndActivatePolarKey(rawKey: String): Pair<Boolean, String> {
        val key = rawKey.trim()
        if (key.length < 8) return Pair(false, "License key is too short.")
        return try {
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
            val escaped = key.replace("\\", "\\\\").replace("\"", "\\\"")
            val body = """{"key":"$escaped","organization_id":"$POLAR_ORG_ID"}"""
            val req = HttpRequest.newBuilder()
                .uri(URI.create("https://api.polar.sh/v1/customer-portal/license-keys/validate"))
                .timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
            val resp = client.send(req, HttpResponse.BodyHandlers.ofString())
            if (resp.statusCode() in 200..299 && (resp.body().contains("\"granted\"") || resp.body().contains("\"active\"") || resp.body().contains("\"id\""))) {
                myState.proActive = true
                myState.licenseKey = key
                Pair(true, "EnvGuard Pro activated! Workspace Leak Scanner is unlocked.")
            } else {
                Pair(false, "Invalid or inactive Polar license key (HTTP ${resp.statusCode()}).")
            }
        } catch (e: Exception) {
            Pair(false, "Could not reach Polar license server: ${e.message}")
        }
    }

    companion object {
        const val POLAR_ORG_ID = "851767e0-8e67-4d0e-aa95-508a41d0eb48"
        const val PRO_CHECKOUT_URL = "https://buy.polar.sh/polar_cl_hPMytdCtbvhfpxAdcRIx4P7Lj6TLbGvqkcbs20LGv9x"

        fun getInstance(): EnvGuardStateService =
            ApplicationManager.getApplication().getService(EnvGuardStateService::class.java)
    }
}
