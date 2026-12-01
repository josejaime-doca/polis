package net.polis.app

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import net.polis.core.Crypto
import net.polis.core.b64
import net.polis.core.unb64

/**
 * Bloqueo de la interfaz. El PIN se guarda como hash scrypt con sal, cifrado además con una
 * clave del Android Keystore: aunque alguien copie los archivos de la app, no puede probar
 * PINs fuera del móvil. Tras 5 fallos, cada intento extra obliga a esperar el doble.
 * El nodo sigue sincronizando en segundo plano: el bloqueo protege el acceso a la app.
 */
class AppLock(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("polis_lock", Context.MODE_PRIVATE)
    private var backgroundSince = 0L

    private val _state = MutableStateFlow(load())
    val state: StateFlow<LockState> = _state

    val authenticators: Int
        get() = if (Build.VERSION.SDK_INT >= 30) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    private fun biometricAvailable() =
        BiometricManager.from(ctx).canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS

    private fun load(): LockState {
        val mode = runCatching { LockMode.valueOf(prefs.getString("mode", "NONE")!!) }.getOrDefault(LockMode.NONE)
        return LockState(
            mode = mode,
            locked = mode != LockMode.NONE,
            biometricAvailable = biometricAvailable(),
            timeoutSec = prefs.getInt("timeout", 0),
            hideContent = prefs.getBoolean("hide", true),
            blockedUntil = prefs.getLong("blocked_until", 0),
            failedAttempts = prefs.getInt("failed", 0),
            suggested = prefs.getBoolean("suggested", false),
        )
    }

    fun refreshAvailability() = _state.update { it.copy(biometricAvailable = biometricAvailable()) }

    fun onBackground() {
        backgroundSince = SystemClock.elapsedRealtime()
    }

    fun onForeground() {
        val st = _state.value
        if (st.mode == LockMode.NONE || st.locked || backgroundSince == 0L) return
        val elapsed = (SystemClock.elapsedRealtime() - backgroundSince) / 1000
        if (elapsed >= st.timeoutSec) _state.update { it.copy(locked = true) }
    }

    fun lockNow() = _state.update { it.copy(locked = it.mode != LockMode.NONE) }

    fun unlock() {
        prefs.edit().putInt("failed", 0).putLong("blocked_until", 0).apply()
        backgroundSince = 0L
        _state.update { it.copy(locked = false, failedAttempts = 0, blockedUntil = 0) }
    }

    suspend fun checkPin(pin: String): Boolean {
        val st = _state.value
        if (System.currentTimeMillis() < st.blockedUntil) return false
        val salt = prefs.getString("pin_salt", null)?.unb64() ?: return false
        val raw = prefs.getString("pin_hash", null) ?: return false
        val wrapped = runCatching { KeystoreCipher.decrypt(raw.unb64()).decodeToString() }.getOrNull()
        val computed = withContext(Dispatchers.Default) { hash(pin, salt) }
        // Compatibilidad con la 0.4.0, que guardaba el hash sin envolver: se migra al acertar.
        val ok = constantTimeEquals(computed, wrapped ?: raw)
        if (ok && wrapped == null) prefs.edit().putString("pin_hash", KeystoreCipher.encrypt(computed.encodeToByteArray()).b64()).apply()
        if (ok) return true
        val failed = st.failedAttempts + 1
        val until = if (failed >= 5) System.currentTimeMillis() + 30_000L * (1L shl minOf(failed - 5, 8)) else 0L
        prefs.edit().putInt("failed", failed).putLong("blocked_until", until).apply()
        _state.update { it.copy(failedAttempts = failed, blockedUntil = until) }
        return false
    }

    suspend fun setMode(mode: LockMode, pin: String?) {
        val edit = prefs.edit().putString("mode", mode.name)
        if (mode == LockMode.PIN) {
            require(pin != null && pin.length in 4..8 && pin.all { it.isDigit() }) { "El PIN debe tener entre 4 y 8 cifras" }
            val salt = Crypto.randomBytes(16)
            val h = withContext(Dispatchers.Default) { hash(pin, salt) }
            edit.putString("pin_salt", salt.b64()).putString("pin_hash", KeystoreCipher.encrypt(h.encodeToByteArray()).b64())
        } else {
            edit.remove("pin_salt").remove("pin_hash")
        }
        edit.putBoolean("suggested", true).apply()
        _state.update { it.copy(mode = mode, locked = false, suggested = true) }
    }

    fun setTimeout(seconds: Int) {
        prefs.edit().putInt("timeout", seconds).apply()
        _state.update { it.copy(timeoutSec = seconds) }
    }

    fun setHide(hide: Boolean) {
        prefs.edit().putBoolean("hide", hide).apply()
        _state.update { it.copy(hideContent = hide) }
    }

    fun markSuggested() {
        prefs.edit().putBoolean("suggested", true).apply()
        _state.update { it.copy(suggested = true) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    private fun hash(pin: String, salt: ByteArray): String = Crypto.scrypt(pin.encodeToByteArray(), salt, 16384, 8, 1, 32).b64()
}
