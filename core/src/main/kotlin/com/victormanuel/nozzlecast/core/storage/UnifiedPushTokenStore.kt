package com.victormanuel.nozzlecast.core.storage

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Holds the current UnifiedPush registration — its random connection token and the distributor
 * package it was sent to — inside encrypted [CredentialStore] storage.
 *
 * The distributor echoes the token in every broadcast it sends back, which is the only thing that
 * tells a genuine distributor apart from another installed app targeting the exported receiver.
 * The package is kept with it because the distributor never reports its own package name, and
 * every broadcast carrying the token has to be scoped to that package. Both are written as one
 * value so a registration is never half-stored.
 * A read that is [ReadResult.Unavailable] never matches and never looks like "no registration".
 */
class UnifiedPushTokenStore(
    private val credentials: CredentialStore,
) {
    sealed interface Status {
        data class Present(val token: String, val distributorPackage: String) : Status
        data object Missing : Status
        data object Unavailable : Status
    }

    private val mutex = Mutex()
    private val secureRandom = SecureRandom()

    suspend fun status(): Status = mutex.withLock { statusLocked() }

    /**
     * Replaces the stored registration with a fresh random token for [distributorPackage]; null
     * when encrypted storage rejects the write.
     */
    suspend fun rotate(distributorPackage: String): String? = mutex.withLock {
        require(distributorPackage.isNotBlank() && SEPARATOR !in distributorPackage) {
            "Invalid distributor package"
        }
        val bytes = ByteArray(TOKEN_BYTES).also { secureRandom.nextBytes(it) }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        if (credentials.set(KEY_REGISTRATION, token + SEPARATOR + distributorPackage)) token else null
    }

    suspend fun matches(candidate: String?): Boolean = registrationFor(candidate) != null

    /** The stored registration when [candidate] is its token, otherwise null. */
    suspend fun registrationFor(candidate: String?): Status.Present? = mutex.withLock {
        (statusLocked() as? Status.Present)?.takeIf { tokenEquals(it.token, candidate) }
    }

    suspend fun clear(): Boolean = mutex.withLock { credentials.remove(KEY_REGISTRATION) }

    /**
     * Forgets the registration only while [token] is still the stored one, so cleanup after an old
     * registration cannot delete a newer one. True when that registration is no longer stored.
     */
    suspend fun clearIfMatches(token: String): Boolean = mutex.withLock {
        when (val status = statusLocked()) {
            is Status.Present ->
                if (tokenEquals(status.token, token)) credentials.remove(KEY_REGISTRATION) else true
            Status.Missing -> true
            Status.Unavailable -> false
        }
    }

    private fun tokenEquals(stored: String, candidate: String?): Boolean {
        if (candidate.isNullOrEmpty()) return false
        return MessageDigest.isEqual(stored.toByteArray(Charsets.UTF_8), candidate.toByteArray(Charsets.UTF_8))
    }

    private suspend fun statusLocked(): Status = when (val result = credentials.read(KEY_REGISTRATION)) {
        is ReadResult.Found -> {
            val token = result.value.substringBefore(SEPARATOR)
            val distributorPackage = result.value.substringAfter(SEPARATOR, missingDelimiterValue = "")
            if (token.isBlank() || distributorPackage.isBlank()) {
                Status.Missing
            } else {
                Status.Present(token, distributorPackage)
            }
        }
        ReadResult.NotFound -> Status.Missing
        is ReadResult.Unavailable -> Status.Unavailable
    }

    companion object {
        const val KEY_REGISTRATION = "unifiedpush.registration"
        private const val TOKEN_BYTES = 32
        private const val SEPARATOR = "\n"
    }
}
