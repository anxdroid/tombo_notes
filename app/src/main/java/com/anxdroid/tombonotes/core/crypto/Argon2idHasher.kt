package com.anxdroid.tombonotes.core.crypto

import com.lambdapioneer.argon2kt.Argon2Kt
import com.lambdapioneer.argon2kt.Argon2Mode
import javax.inject.Inject
import javax.inject.Singleton

/** Astrazione su Argon2id: permette di testare il crypto manager sulla JVM senza librerie native. */
fun interface Argon2idHasher {
    fun hash(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        memoryKiB: Int,
        parallelism: Int,
        outputLength: Int,
    ): ByteArray
}

@Singleton
class Argon2KtHasher @Inject constructor() : Argon2idHasher {
    private val argon2 by lazy { Argon2Kt() }

    override fun hash(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        memoryKiB: Int,
        parallelism: Int,
        outputLength: Int,
    ): ByteArray = argon2.hash(
        mode = Argon2Mode.ARGON2_ID,
        password = password,
        salt = salt,
        tCostInIterations = iterations,
        mCostInKibibyte = memoryKiB,
        parallelism = parallelism,
        hashLengthInBytes = outputLength,
    ).rawHashAsByteArray()
}
