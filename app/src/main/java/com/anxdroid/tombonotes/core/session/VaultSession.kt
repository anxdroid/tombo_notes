package com.anxdroid.tombonotes.core.session

import com.anxdroid.tombonotes.core.crypto.BitwardenCryptoException
import com.anxdroid.tombonotes.core.crypto.SymmetricCryptoKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

enum class VaultState { Loading, NoAccount, Locked, Unlocked }

/**
 * Unico custode delle chiavi decifrate in RAM. [lock] le azzera tutte.
 * Nessun'altra classe deve conservare riferimenti duraturi a [SymmetricCryptoKey].
 */
@Singleton
class VaultSession @Inject constructor() {
    private val _state = MutableStateFlow(VaultState.Loading)
    val state: StateFlow<VaultState> = _state.asStateFlow()

    @Volatile private var userKey: SymmetricCryptoKey? = null
    @Volatile private var stretchedMasterKey: SymmetricCryptoKey? = null
    @Volatile private var privateKey: ByteArray? = null
    private val orgKeys = ConcurrentHashMap<String, SymmetricCryptoKey>()

    @Volatile var userId: String? = null
        private set

    val isUnlocked: Boolean get() = userKey != null

    fun setState(state: VaultState) {
        _state.value = state
    }

    fun unlock(userId: String, userKey: SymmetricCryptoKey, stretched: SymmetricCryptoKey?, privateKey: ByteArray?) {
        clearKeys()
        this.userId = userId
        this.userKey = userKey
        this.stretchedMasterKey = stretched
        this.privateKey = privateKey
    }

    fun markUnlocked() {
        _state.value = VaultState.Unlocked
    }

    fun setOrganizationKeys(keys: Map<String, SymmetricCryptoKey>) {
        orgKeys.values.forEach { it.wipe() }
        orgKeys.clear()
        orgKeys.putAll(keys)
    }

    fun requireUserKey(): SymmetricCryptoKey = userKey ?: throw VaultLockedException()

    fun requirePrivateKey(): ByteArray = privateKey ?: throw BitwardenCryptoException("RSA private key unavailable")

    fun stretchedMasterKey(): SymmetricCryptoKey? = stretchedMasterKey

    /** Chiave dell'owner del cipher: org key per le note condivise, user key per le personali. */
    fun keyFor(organizationId: String?): SymmetricCryptoKey =
        if (organizationId == null) requireUserKey()
        else orgKeys[organizationId] ?: throw BitwardenCryptoException("Missing key for organization")

    fun hasOrgKey(organizationId: String) = orgKeys.containsKey(organizationId)

    fun lock(hasAccount: Boolean = true) {
        clearKeys()
        _state.value = if (hasAccount) VaultState.Locked else VaultState.NoAccount
    }

    private fun clearKeys() {
        userKey?.wipe(); userKey = null
        stretchedMasterKey?.wipe(); stretchedMasterKey = null
        privateKey?.fill(0); privateKey = null
        orgKeys.values.forEach { it.wipe() }
        orgKeys.clear()
    }
}

class VaultLockedException : IllegalStateException("Vault is locked")
