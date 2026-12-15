package com.victormanuel.nozzlecast.core

import com.victormanuel.nozzlecast.core.model.AlertFeedState
import com.victormanuel.nozzlecast.core.network.BambuddyApiClient
import com.victormanuel.nozzlecast.core.network.NozzleCastJson
import com.victormanuel.nozzlecast.core.network.RelayAlertClient
import com.victormanuel.nozzlecast.core.network.RelayCoverClient
import com.victormanuel.nozzlecast.core.network.WebPushCrypto
import com.victormanuel.nozzlecast.core.storage.BambuddyConfigStore
import com.victormanuel.nozzlecast.core.storage.InMemoryAlertPersistence
import com.victormanuel.nozzlecast.core.storage.InMemoryCredentialStore
import com.victormanuel.nozzlecast.core.storage.RelayConfigStore
import com.victormanuel.nozzlecast.core.storage.UnifiedPushTokenStore
import com.victormanuel.nozzlecast.core.storage.WebPushKeyStore
import com.victormanuel.nozzlecast.core.store.AlertSyncEngine
import com.victormanuel.nozzlecast.core.store.AppStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebPushCryptoTests {
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    @Test
    fun `matches official IETF RFC 8291 Section 5 test vector`() {
        val receiverKeyPair = WebPushCrypto.keyPairFromRawPrivateKey(
            rawPrivateKeyBase64Url = "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94",
            p256dhBase64Url = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4",
            authBase64Url = "BTBZMqHH6r4Tts7J_aSIgg",
        )
        val rfcSalt = Base64.getUrlDecoder().decode("DGv6ra1nlYgDCS1FRnbzlw")
        val plaintext = "When I grow up, I want to be a watermelon".toByteArray(Charsets.UTF_8)

        val encrypted = WebPushCrypto.encryptAes128Gcm(
            plaintext = plaintext,
            recipientP256dhBase64Url = receiverKeyPair.p256dhBase64Url,
            recipientAuthBase64Url = receiverKeyPair.authBase64Url,
            salt = rfcSalt,
            senderRawPrivateKeyBase64Url = "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw",
            recordSize = 4096,
        )
        val expectedBody = Base64.getUrlDecoder().decode(
            "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN",
        )
        assertTrue(encrypted.contentEquals(expectedBody), "Encrypted RFC 8291 body must match Section 5 byte-for-byte")

        val decrypted = WebPushCrypto.decryptAes128Gcm(expectedBody, receiverKeyPair)
        assertEquals("When I grow up, I want to be a watermelon", decrypted.toString(Charsets.UTF_8))
    }

    @Test
    fun `decrypts Node nozzlecast-relay RFC 8291 alert and live_print vectors`() {
        val keyPair = WebPushCrypto.keyPairFromRawPrivateKey(
            rawPrivateKeyBase64Url = "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94",
            p256dhBase64Url = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4",
            authBase64Url = "BTBZMqHH6r4Tts7J_aSIgg",
        )

        val alertBytes = Base64.getUrlDecoder().decode(
            "ABEiM0RVZneImaq7zN3u_wAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A9sfWxWIEIvPtYIiH7fSI-LV5qKSENQFOz5uCraJJWV1y9FYLK3A0y66eKArRSMEzjE8_V14Qp77lz3uXrN4gKhP7lQ17aTTeCKzcnBuw97kBE9_qd5R_78n_sSFrSASN7n1W2jJZptBEKClM9_IJec-z-eT2BrABe7VuV_gZC-cOcotsqQymvPT3dKYWFCK27vWWY-FMSTRSPtZtsJuIf1zMSh8cHCIeTM3KD-lNwfoXEX3BgOVsmsNB_mqiT9CJyVwVZaeoynyynh5AvG9oe_ncyAXTqSjbHFi_xcgTVHq-GRjg_blZjz93jbB5dLlZrGa3A",
        )
        val livePrintBytes = Base64.getUrlDecoder().decode(
            "_-7dzLuqmYh3ZlVEMyIRAAAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_eUT4JiShBOzTo4P8XaNRzLNtP5KeBGMRX7w3dqcmL_EYOSnAKsAeWKJgQ19mwxGbCCzpZbyo5sSug6WvucAa3yM4Bman_DiFc79IUflFbq0w5b_EXYB3mmVK7sv9aIGFc083OqZnlw7MJza9xMnOBQ6P1hPRhhl9R2xl4JZZrz9HPAhjsqi2OlsDNiXcsSknqGtV5-XX1UjiBcKKAFdQYsAtS3pPDrub67b4rA-ABX9rsD6yt7k1pmCLgjIuDR699nXQ6b9MtKGD166OfCOMj-Svoh-XRpBYN4JbCPSQFz1TR1nEBZSWfta1U4rrH0GGiu9ffzuw9-b2lQEFVng",
        )

        val alertJson = WebPushCrypto.decryptAes128Gcm(alertBytes, keyPair).toString(Charsets.UTF_8)
        val liveJson = WebPushCrypto.decryptAes128Gcm(livePrintBytes, keyPair).toString(Charsets.UTF_8)

        assertEquals(
            """{"type":"bambuddy_alert","id":"alert-e2e-1","title":"Print Failed","body":"First layer inspection failed","printerName":"Vic H2C","event":"print_failed","timestamp":"2026-12-04T12:00:00Z","hasPhoto":false,"timeSensitive":true}""",
            alertJson,
        )
        assertEquals(
            """{"type":"live_print","printerId":"h2c-1","printerName":"Vic H2C","state":"Printing","progress":72,"currentLayer":45,"totalLayers":100,"remainingMinutes":42,"jobName":"Gridfinity Bin","hmsCount":1,"hmsSeverity":"warning","hasCover":false}""",
            liveJson,
        )
    }

    @Test
    fun `random keypair round-trip rejects wrong keys and tampered ciphertext`() {
        val kp1 = WebPushCrypto.generateKeyPair()
        val kp2 = WebPushCrypto.generateKeyPair()
        val payload = """{"type":"bambuddy_alert","id":"a1","title":"Test","body":"Hello"}""".toByteArray(Charsets.UTF_8)

        val ciphertext = WebPushCrypto.encryptAes128Gcm(
            plaintext = payload,
            recipientP256dhBase64Url = kp1.p256dhBase64Url,
            recipientAuthBase64Url = kp1.authBase64Url,
        )
        assertFalse(WebPushCrypto.looksLikePlaintextJson(ciphertext))
        assertTrue(WebPushCrypto.looksLikePlaintextJson("  {\"ok\":true}".toByteArray()))

        val roundTrip = WebPushCrypto.decryptAes128Gcm(ciphertext, kp1)
        assertTrue(roundTrip.contentEquals(payload))

        assertFailsWith<Exception> {
            WebPushCrypto.decryptAes128Gcm(ciphertext, kp2)
        }

        val tampered = ciphertext.copyOf()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0xFF).toByte()
        assertFailsWith<Exception> {
            WebPushCrypto.decryptAes128Gcm(tampered, kp1)
        }
    }

    @Test
    fun `WebPushKeyStore persists keypair and preserves existing keys on Unavailable`() = runTest {
        val creds = InMemoryCredentialStore()
        val keyStore = WebPushKeyStore(creds)

        val first = keyStore.getOrCreateKeyPair()
        assertNotNull(first)
        assertEquals(first, keyStore.currentKeyPair())

        creds.simulatedReadUnavailable = IllegalStateException("Keystore locked")
        assertNull(keyStore.currentKeyPair())
        assertNull(keyStore.getOrCreateKeyPair())

        creds.simulatedReadUnavailable = null
        assertEquals(first, keyStore.currentKeyPair())
    }

    @Test
    fun `AppStore registers E2E keys, upgrades unencrypted endpoint, and decrypts incoming push bytes`() = runTest {
        val creds = InMemoryCredentialStore()
        val bambuddyStore = BambuddyConfigStore(creds)
        val relayStore = RelayConfigStore(creds)
        val keyStore = WebPushKeyStore(creds)
        val persistence = InMemoryAlertPersistence(
            AlertFeedState(
                deviceKey = "device-e2e-1",
                unifiedPushEndpoint = "https://ntfy.sh/up-topic",
                unifiedPushDistributor = "io.heckel.ntfy",
                unifiedPushEncrypted = false,
            ),
        )
        relayStore.save(urlString = "https://relay.example.com", authSecret = "relay-secret")

        val recordedBodies = mutableListOf<String>()
        val http = HttpClient(MockEngine { req ->
            when {
                req.url.encodedPath == "/unifiedpush/register" && req.method == HttpMethod.Post -> {
                    recordedBodies += (req.body as TextContent).text
                    respond("""{"ok":true}""", HttpStatusCode.OK, jsonHeaders)
                }
                else -> respond("""{}""", HttpStatusCode.OK, jsonHeaders)
            }
        })

        val syncEngine = AlertSyncEngine(
            persistence = persistence,
            relayAlertClient = RelayAlertClient(httpClient = http),
            relayCoverClient = RelayCoverClient(httpClient = http),
        )
        val store = AppStore(
            bambuddyConfigStore = bambuddyStore,
            relayConfigStore = relayStore,
            bambuddyClientFactory = { url, key, backend ->
                BambuddyApiClient(baseUrl = url, apiKey = key, inventory = backend, httpClient = http)
            },
            relayCoverClient = RelayCoverClient(httpClient = http),
            relayAlertClient = RelayAlertClient(httpClient = http),
            alertSyncEngine = syncEngine,
            webPushKeyStore = keyStore,
        )

        store.initialize()
        assertTrue(store.state.value.unifiedPushEncrypted)
        assertEquals(1, recordedBodies.size)
        val bodyObj = NozzleCastJson.parseToJsonElement(recordedBodies.single()).jsonObject
        val sentP256dh = bodyObj["p256dh"]?.jsonPrimitive?.content
        val sentAuth = bodyObj["auth"]?.jsonPrimitive?.content
        assertNotNull(sentP256dh)
        assertNotNull(sentAuth)

        // Plaintext JSON fallback works for legacy relays that have never sent ciphertext
        val plainRes = store.handleIncomingPushBytes(
            """{"type":"alert","id":"plain-1","title":"Legacy Alert","body":"Plaintext fallback"}""".toByteArray(),
        )
        assertTrue(plainRes is AlertSyncEngine.PushHandleResult.Alert)
        assertTrue(store.state.value.alertHistory.any { it.id == "plain-1" })

        // Encrypted binary alert decrypts and adds alert to history
        val encryptedAlert = WebPushCrypto.encryptAes128Gcm(
            plaintext = """{"type":"alert","id":"e2e-99","title":"Print Stopped","body":"Paused by user","printerName":"Vic P1S"}""".toByteArray(),
            recipientP256dhBase64Url = sentP256dh,
            recipientAuthBase64Url = sentAuth,
        )
        val encRes = store.handleIncomingPushBytes(encryptedAlert)
        assertTrue(encRes is AlertSyncEngine.PushHandleResult.Alert)
        assertTrue(store.state.value.alertHistory.any { it.id == "e2e-99" })

        // Once the registration has delivered ciphertext, plaintext is a downgrade and is dropped
        val downgradeJson = """{"type":"alert","id":"plain-2","title":"Downgrade","body":"Unencrypted"}"""
        assertEquals(AlertSyncEngine.PushHandleResult.Ignored, store.handleIncomingPushBytes(downgradeJson.toByteArray()))
        assertEquals(AlertSyncEngine.PushHandleResult.Ignored, store.handleIncomingPush(downgradeJson))
        assertTrue(store.state.value.alertHistory.none { it.id == "plain-2" })

        // Routine updates to the same registration keep the confirmation: re-saving the same relay
        // and the distributor re-sending the same endpoint
        store.saveRelay(urlString = "https://relay.example.com", authSecret = "relay-secret")
        store.onUnifiedPushEndpoint("https://ntfy.sh/up-topic", "io.heckel.ntfy")
        assertEquals(AlertSyncEngine.PushHandleResult.Ignored, store.handleIncomingPush(downgradeJson))

        // A different endpoint is a new registration that has not proven it encrypts
        store.onUnifiedPushEndpoint("https://ntfy.sh/other-topic", "io.heckel.ntfy")
        val newEndpointJson = """{"type":"alert","id":"plain-3","title":"New endpoint","body":"Unencrypted"}"""
        assertTrue(store.handleIncomingPush(newEndpointJson) is AlertSyncEngine.PushHandleResult.Alert)
        assertTrue(store.handleIncomingPushBytes(encryptedAlert) !is AlertSyncEngine.PushHandleResult.Ignored)
        assertEquals(AlertSyncEngine.PushHandleResult.Ignored, store.handleIncomingPush(downgradeJson))

        // Pointing at another relay, which may be an older one, allows plaintext again
        store.saveRelay(urlString = "https://relay2.example.com", authSecret = "relay-secret")
        assertTrue(store.handleIncomingPush(downgradeJson) is AlertSyncEngine.PushHandleResult.Alert)
    }

    @Test
    fun `UnifiedPushTokenStore rotates random tokens and never matches when missing or unavailable`() = runTest {
        val creds = InMemoryCredentialStore()
        val tokens = UnifiedPushTokenStore(creds)

        assertEquals(UnifiedPushTokenStore.Status.Missing, tokens.status())
        assertFalse(tokens.matches(null))
        assertFalse(tokens.matches(""))
        assertFalse(tokens.matches("default"))

        val first = tokens.rotate("io.heckel.ntfy")
        assertNotNull(first)
        assertTrue(first.length >= 43)
        assertTrue(tokens.matches(first))
        assertFalse(tokens.matches(first + "x"))
        assertFalse(tokens.matches(null))
        assertEquals(UnifiedPushTokenStore.Status.Present(first, "io.heckel.ntfy"), tokens.status())
        assertEquals("io.heckel.ntfy", tokens.registrationFor(first)?.distributorPackage)
        assertNull(tokens.registrationFor("default"))

        val second = tokens.rotate("org.example.distributor")
        assertNotNull(second)
        assertTrue(first != second)
        assertFalse(tokens.matches(first))
        assertTrue(tokens.matches(second))
        assertEquals("org.example.distributor", tokens.registrationFor(second)?.distributorPackage)

        // Clearing on behalf of the replaced registration leaves the current one alone.
        assertTrue(tokens.clearIfMatches(first))
        assertTrue(tokens.matches(second))

        creds.simulatedReadUnavailable = IllegalStateException("Keystore locked")
        assertEquals(UnifiedPushTokenStore.Status.Unavailable, tokens.status())
        assertFalse(tokens.matches(second))
        assertFalse(tokens.clearIfMatches(second))
        creds.simulatedReadUnavailable = null
        assertTrue(tokens.matches(second))

        creds.simulatedWriteFailure = true
        assertNull(tokens.rotate("io.heckel.ntfy"))
        creds.simulatedWriteFailure = false
        assertTrue(tokens.matches(second))

        assertTrue(tokens.clearIfMatches(second))
        assertEquals(UnifiedPushTokenStore.Status.Missing, tokens.status())
        assertFalse(tokens.matches(second))
        assertTrue(tokens.clearIfMatches(second))
    }
}
