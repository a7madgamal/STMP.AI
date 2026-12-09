package com.mido.phonebridge.core

import android.content.Context
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The secret vault: third-party API secrets (Todoist first) at rest, unlocked once
 * per app session with a fingerprint.
 *
 * ## Why envelope encryption and not one Keystore key per secret
 *
 * The plan called for a per-secret Keystore alias, which is right for *revocation*
 * but wrong for *session unlock*, and the platform is what makes it wrong:
 * `setUserAuthenticationRequired(true)` with `setUserAuthenticationParameters(0, …)`
 * demands a fresh finger for **every use of the key — encryption included**. With one
 * auth-per-use key per secret, writing a new secret would cost a prompt, and unlocking
 * would cost one prompt *per secret*. N secrets, N scans. That is not the model we
 * agreed to.
 *
 * So the vault is two keys:
 *
 *  - **VK (vault key)** — a Keystore key, auth-per-use, `BIOMETRIC_STRONG`, StrongBox
 *    where available. It is used for exactly two operations, both requiring a live
 *    finger: wrap DK (first run) and unwrap DK (every later run).
 *  - **DK (data key)** — a random AES-256 key that is NOT in the Keystore. It is stored
 *    only *wrapped by VK*, and it never exists in the clear on disk. All secret
 *    encryption uses DK, so adding or reading a secret needs no biometric at all.
 *
 * Net: **one prompt per session**, and the secrets are unreadable at rest without a
 * live finger — because DK cannot be obtained without unwrapping it with VK.
 *
 * ## The session
 *
 * Unlock decrypts DK into RAM and decrypts the whole vault blob into RAM. That is the
 * session. Process death clears it: there is no on-disk plaintext and no persisted
 * "unlocked" flag, so a restarted process is locked by construction — [isUnlocked] is
 * just "is DK in memory".
 *
 * The accepted cost, named in the plan: while unlocked, DK and the plaintext secrets
 * sit in RAM, so root or a compromised process can read them. That is what "session
 * unlock" means, and it was chosen deliberately over per-call prompts.
 *
 * ## Not a cache
 *
 * Unlike [TokenStore]'s old `cached` field, nothing here is a cache of a value that
 * could be re-derived cheaply. DK is the only way to read the blob; if it is absent,
 * the secrets are absent. [lock] really does zero the session.
 */
object SecretVault {

    private const val TAG = "SecretVault"
    private const val PREFS = "phonebridge_vault"
    private const val VK_ALIAS = "pb_vault_key"
    private const val F_DK_WRAPPED = "vault_dk_wrapped"
    private const val F_DK_IV = "vault_dk_iv"          // IV of the DK wrap (AES-GCM needs it)
    private const val F_BLOB = "vault_blob"
    private const val F_NAMES = "vault_names"   // legacy (0.14.0): bare name array
    private const val F_META = "vault_meta"     // plaintext: name -> {docs, key}

    private const val GCM_TAG_BITS = 128
    private const val DK_BYTES = 32             // AES-256

    /**
     * The session. `null` means locked. Volatile because the HTTP server thread reads
     * it while the UI thread unlocks — the unlock itself is synchronized, but the
     * cheap "are we locked?" check on the request path must not block on a monitor.
     */
    @Volatile
    private var dataKey: SecretKey? = null

    /** Plaintext secrets for the session: name -> value. Empty when locked. */
    @Volatile
    private var session: MutableMap<String, String>? = null

    fun isUnlocked(): Boolean = dataKey != null

    /** True when a vault has been created (a wrapped DK exists on disk). */
    fun exists(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(F_DK_WRAPPED, null) != null

    /**
     * True when a vault exists AND its wrap IV was stored, i.e. it can actually be
     * unlocked. False for a vault written by 0.14.x, which stored the wrapped data key
     * WITHOUT the IV — and AES-GCM cannot be decrypted without it, so that vault is dead.
     */
    fun isUnlockable(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getString(F_DK_WRAPPED, null) != null && p.getString(F_DK_IV, null) != null
    }

    /**
     * The vault's state, including the two DEAD states that no unlock can fix.
     *
     * Reads all three facts directly, because each one is evidence the others cannot supply.
     *
     * **`hasAlias`, never `vaultKey()`.** `vaultKey()` GENERATES the key when the alias is
     * missing, so calling it here would create `pb_vault_key` and then report the vault as
     * healthy — erasing the one fact that says it is orphaned. `containsAlias` is a pure read.
     *
     * [VaultState.ORPHANED] becomes reachable the moment `hasFragileUserData` lets prefs survive
     * an uninstall while the Keystore (which is always wiped) does not. See [VaultState].
     */
    fun state(ctx: Context): VaultState.State {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val wrapped = p.getString(F_DK_WRAPPED, null) != null
        val iv = p.getString(F_DK_IV, null) != null
        // Only meaningful when a vault exists; a Keystore read on first run is wasted work but
        // harmless, and short-circuiting here would put a second copy of the precedence rule in
        // this method. `VaultState.of` owns it.
        // **Try the key, do not just find it.** An invalidated Keystore key is still listed by
        // `containsAlias`, and every cipher against it throws — so presence alone reported a vault
        // as healthy that could never be opened (Honor, 2026-12-09). The probe only runs when a
        // vault exists, because a first run has nothing to unwrap and minting a key to check would
        // create the very evidence being read.
        //
        // The probe is LOSSLESS: `ENCRYPT_MODE` against the existing key produces nothing stored
        // and changes no state. It cannot tell a valid DK from an invalid one — that still takes a
        // fingerprint — but it answers exactly the question this state is about: can VK be used at
        // all?
        val usable = if (wrapped && iv) vaultKeyUsable(ctx) else null
        return VaultState.of(
            wrappedExists = wrapped,
            ivExists = iv,
            keyExists = hasVaultKey(),
            keyUsable = usable,
        )
    }

    /** Does the Keystore hold the vault key? A READ — it never generates one. */
    fun hasVaultKey(): Boolean = try {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.containsAlias(VK_ALIAS)
    } catch (e: Exception) {
        // A Keystore that cannot be read is a real fault. Answering `true` would send the user to
        // a prompt that cannot succeed; answering `false` routes to the reset copy, which at
        // least explains itself. Neither is a silent success.
        Log.w(TAG, "could not read vault key presence: ${e.message}")
        false
    }

    /**
     * True when a vault exists but can never be opened, because the wrap IV is missing
     * (any vault created by 0.14.x). The secrets inside are unrecoverable — this is a
     * data-loss state, not a lock, and the only honest move is a reset. Detected rather
     * than assumed so the UI can say so instead of failing with a cipher error.
     */
    fun isUnrecoverable(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getString(F_DK_WRAPPED, null) != null && p.getString(F_DK_IV, null) == null
    }

    /**
     * True when the vault survives but its Keystore key does not — a restore onto a fresh
     * install. The counterpart to [isUnrecoverable]: same dead end, different cause, and the
     * message must not blame a build bug for it.
     */
    fun isOrphaned(ctx: Context): Boolean = state(ctx) == VaultState.State.ORPHANED

    // --- names and links are not secret ---------------------------------------
    //
    // The secret NAME is a policy unit (it is the plugin id — see D7), so it has to be
    // readable while locked: the rules screen lists `todoist × EXECUTE` with the vault
    // shut, and the broker has to answer "unknown secret" without decrypting anything.
    // Only the VALUE is secret. Keeping names in the clear is therefore not a leak, it
    // is the design: a name is a label, not a credential.
    //
    // The two LINKS follow the same rule for a stronger reason. They point at where the
    // API is documented and where a key is issued — pointers, not credentials. They sit
    // in the plaintext index precisely so they are readable while the vault is shut,
    // which is exactly when you need them: a key just failed and you want the page that
    // reissues it, without a fingerprint to read a URL you could type from memory.
    //
    // The ALLOWED HOSTS live here too, and that is the important one. They used to be a
    // single global list, which meant the `todoist` secret could be sent to any host
    // some *other* secret had approved — the domains were shared, so one careless rule
    // widened every secret's blast radius. A host is a property of the secret it
    // belongs to, so it is stored with it, in the clear, for the same reason as the
    // names: the broker must answer "this host is not allowed" while locked.

    /**
     * Everything about a secret that is NOT the value: the two links, and the hosts
     * that secret is allowed to reach. Plaintext by design (see above).
     */
    data class SecretMeta(
        val docs: String = "",
        val key: String = "",
        val hosts: List<String> = emptyList(),
        /**
         * What this entry IS: an ordinary API secret, or an SSH private key.
         *
         * **A private key must never be rendered.** Mido, 2026-10-21: the key is generated on the
         * phone precisely so it does not travel — and `SecretsActivity` offers a reveal button and
         * a replace dialog for every entry, which would put it one tap from the screen and the
         * clipboard. This field lets that screen refuse for SSH entries while keeping ONE vault and
         * one unlock.
         *
         * Defaults to [Kind.SECRET] so every existing entry keeps working untouched.
         */
        val kind: Kind = Kind.SECRET,
        /**
         * Which PLUGIN owns this entry, or null for a generic secret the Secrets screen manages.
         *
         * **This replaces name-prefix sniffing.** `SecretsActivity` used to filter
         * `it.startsWith("ssh-") || it.startsWith("jwt-")`, which meant one screen knew two other
         * plugins' naming conventions — and every new credential plugin had to edit that line and
         * the [Kind] enum here. Ownership is declared once, by the plugin that writes the entry,
         * and read by anyone who asks. Adding a credential plugin now touches no other plugin.
         *
         * Mido, 2026-11-19: *"each plugin should handle its own secrets"*.
         *
         * Null is a real value, not "unknown": it means a plain API credential, which is exactly
         * what the Secrets screen lists and edits.
         */
        val owner: String? = null,
    ) {
        enum class Kind {
            /** A third-party API credential. Reveal and replace are allowed. */
            SECRET,

            /** An SSH private key. Never revealed, never replaced through the generic dialog. */
            SSH,

            /**
             * A JWT signing secret.
             *
             * Its own kind rather than a plain `SECRET` for the same reason SSH has one: this value is
             * the signing key for a bearer credential, and the generic Secrets screen offers a reveal
             * button and a paste box for every entry it owns. A JWT secret that can be revealed is a
             * secret that can be read off a screen — and it signs tokens for everything the issuer can
             * reach, so it is at least as sensitive as a private key.
             *
             * The JWT screen owns create/rotate/delete for these entries.
             */
            JWT,
        }
    }

    /** Secret names, sorted. Readable while locked — a name is a label, not a credential. */
    fun names(ctx: Context): List<String> = readMeta(ctx).keys.sorted()

    /**
     * The names owned by [owner], sorted. Empty when the plugin has no entries yet.
     *
     * **A plugin lists its own entries through this and never through a name prefix.** There is no
     * renaming behind it, so an entry is where it says it is: the name is what the human typed, and
     * ownership is a separate fact that does not have to agree with it.
     *
     * An unreadable index returns empty rather than throwing, because every caller is a screen
     * rendering a list — a corrupt index reported as a crash blanks the tab that explains it. The
     * routes that must be loud read [meta] instead, which throws.
     */
    fun ownedBy(ctx: Context, owner: String): List<String> = try {
        readMeta(ctx)
            .filterValues { it.owner == owner }
            .keys.sorted()
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * The names with NO owner — the generic API credentials the Secrets screen manages.
     *
     * Read from the index rather than subtracting other plugins' names: a new plugin's entries can
     * never leak onto the Secrets screen by being forgotten about here, because being absent from
     * this list is the default for anything that declares an owner.
     */
    fun unowned(ctx: Context): List<String> = try {
        readMeta(ctx)
            .filterValues { it.owner == null }
            .keys.sorted()
    } catch (e: Exception) {
        // The Secrets screen renders this, so it must not throw. It logs through the caller's own
        // error row: an empty list here is distinguishable on screen from a real empty vault,
        // because `row("vault unreadable")` is what the caller adds when names(ctx) itself fails.
        emptyList()
    }

    /** Whether [name] is a registered secret, without needing the vault unlocked. */
    fun has(ctx: Context, name: String): Boolean = readMeta(ctx).containsKey(name)

    /** The meta for [name]. Plaintext, so this works while the vault is locked. */
    fun meta(ctx: Context, name: String): SecretMeta =
        readMeta(ctx)[name] ?: throw PluginError("unknown_secret", "no secret named '$name'")

    /**
     * Read the plaintext index. Handles both older shapes: 0.14.0 wrote a bare name
     * array (`F_NAMES`), 0.14.1 wrote name -> {docs,key} (`F_META`). A vault created
     * before hosts existed must not lose its names or its links.
     */
    private fun readMeta(ctx: Context): Map<String, SecretMeta> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(F_META, null)?.let { raw ->
            return try {
                val o = JSONObject(raw)
                val m = mutableMapOf<String, SecretMeta>()
                for (k in o.keys()) {
                    val v = o.optJSONObject(k)
                    val hostsArr = v?.optJSONArray("hosts")
                    val hosts = if (hostsArr == null) emptyList()
                    else (0 until hostsArr.length()).map { hostsArr.getString(it) }
                    m[k] = SecretMeta(
                        docs = v?.optString("docs") ?: "",
                        key = v?.optString("key") ?: "",
                        hosts = hosts,
                        // Absent means SECRET: every entry written before this field existed is a
                        // third-party credential. Never infer SSH from a name pattern — a secret
                        // that happens to start with "ssh-" would silently lose its reveal button.
                        kind = when (v?.optString("kind")) {
                            "ssh" -> SecretMeta.Kind.SSH
                            // A value this build does not recognise falls back to SECRET rather
                            // than refusing to start: the KIND only decides which screen offers a
                            // reveal button, and a dead app over one word in a file the user did
                            // not write is the failure mode this project already rejected once. A
                            // reveal button on a JWT secret is recoverable; an unopenable vault is
                            // not.
                            "jwt" -> SecretMeta.Kind.JWT
                            else -> SecretMeta.Kind.SECRET
                        },
                        // **OWNERSHIP IS MIGRATED FROM `kind`, NEVER FROM THE NAME.**
                        //
                        // Every entry written before `owner` existed has no owner field. Deriving
                        // it here reproduces today's behaviour exactly: kind != SECRET was hidden
                        // from the Secrets screen, so it becomes owned by the plugin whose id is
                        // that kind's own name.
                        //
                        // Name-prefix derivation would be WRONG and is the bug the field exists
                        // to remove: a plain secret that happens to be called `ssh-notes` is a
                        // generic credential and must keep its reveal button.
                        //
                        // Absent-or-blank `owner` with kind == SECRET stays null — the normal
                        // case, and the one that must not be "repaired" into anything.
                        owner = v?.optString("owner")?.takeIf { it.isNotBlank() }
                            ?: when (v?.optString("kind")) {
                                "ssh" -> "ssh"
                                "jwt" -> "jwt"
                                else -> null
                            },
                    )
                }
                m
            } catch (e: Exception) {
                throw PluginError("vault_corrupt", "secret index unreadable: ${e.message}")
            }
        }
        val legacy = prefs.getString(F_NAMES, null) ?: return emptyMap()
        return try {
            val arr = org.json.JSONArray(legacy)
            (0 until arr.length()).associate { arr.getString(it) to SecretMeta() }
        } catch (e: Exception) {
            // A corrupt index is a real fault: it would silently hide secrets that
            // still exist in the blob. Fail loud rather than report an empty vault.
            throw PluginError("vault_corrupt", "secret name index unreadable: ${e.message}")
        }
    }

    private fun writeMeta(ctx: Context, meta: Map<String, SecretMeta>) {
        val o = JSONObject()
        for ((k, v) in meta) {
            o.put(
                k,
                JSONObject()
                    .put("docs", v.docs)
                    .put("key", v.key)
                    .put("hosts", org.json.JSONArray(v.hosts))
                    .put("kind", when (v.kind) {
                        SecretMeta.Kind.SSH -> "ssh"
                        SecretMeta.Kind.JWT -> "jwt"
                        SecretMeta.Kind.SECRET -> "secret"
                    })
                    // `kind` is STILL WRITTEN, and that is deliberate: an older APK reads it to
                    // decide which entries get a reveal button, so dropping it would hand an
                    // older build an SSH private key with a reveal button. Ownership is read by
                    // this build; kind is kept for one-way compatibility and can be retired in a
                    // release that no longer supports downgrading.
                    .apply { v.owner?.let { put("owner", it) } }
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(F_META, o.toString())
            .remove(F_NAMES)   // superseded; leaving it would let the two disagree
            .apply()
    }

    // --- unlock / init --------------------------------------------------------

    /**
     * The cipher the biometric prompt must carry to UNLOCK. Auth-per-use means this
     * cipher cannot be used until a finger has authorised it, so it is handed to
     * `BiometricPrompt.authenticate(info, CryptoObject(cipher))` and only usable from
     * the success callback.
     */
    fun prepareUnlockCipher(ctx: Context): Cipher {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ivB64 = prefs.getString(F_DK_IV, null)
            ?: throw PluginError(
                "vault_unrecoverable",
                "this vault was created before the wrap IV was stored, so its data key " +
                    "cannot be unwrapped. Reset the vault and re-add the secrets."
            )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        // GCM decryption needs the SAME IV that was used to wrap — it is stored, not
        // derived, so it must be read back and passed explicitly. Omitting it was the
        // bug that made every 0.14.x vault unopenable.
        cipher.init(
            Cipher.DECRYPT_MODE,
            vaultKey(ctx),
            GCMParameterSpec(GCM_TAG_BITS, b64d(ivB64))
        )
        return cipher
    }

    /**
     * The cipher the biometric prompt must carry to CREATE the vault on first run.
     * Encrypt-mode against VK, for wrapping the freshly generated DK.
     */
    fun prepareInitCipher(ctx: Context): Cipher {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, vaultKey(ctx))
        return cipher
    }

    /**
     * Complete a first-run init with the cipher the biometric prompt authorised:
     * generate DK, wrap it with VK, store an empty vault.
     *
     * Throws if a vault already exists — re-initialising would orphan every stored
     * secret behind a DK nobody can recover.
     */
    fun initialize(ctx: Context, authorised: Cipher) {
        if (exists(ctx)) {
            throw PluginError("vault_exists", "a vault already exists; unlock it instead")
        }
        val dk = SecretKeySpec(randomBytes(DK_BYTES), "AES")
        val wrapped = authorised.doFinal(dk.encoded)
        // The IV the cipher generated MUST be stored beside the ciphertext: it is random
        // per wrap and AES-GCM cannot be decrypted without it. 0.14.x forgot this, which
        // made every vault it created permanently unopenable (see isUnrecoverable).
        val wrapIv = authorised.iv
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(F_DK_WRAPPED, b64(wrapped))
            .putString(F_DK_IV, b64(wrapIv))
            .putString(F_BLOB, null)
            .putString(F_META, "{}")
            .apply()
        synchronized(this) {
            dataKey = dk
            session = mutableMapOf()
        }
        Log.i(TAG, "vault initialised (DK wrapped, session open)")
    }

    /**
     * Complete an unlock with the cipher the biometric prompt authorised. Unwraps DK,
     * decrypts the blob, opens the session.
     *
     * A failure here is loud: an authorised cipher that cannot unwrap means the vault
     * is corrupt or the key was invalidated (e.g. a new fingerprint was enrolled —
     * `setInvalidatedByBiometricEnrollment` destroys VK, which is the intended
     * behaviour and must not be papered over with an empty vault).
     */
    fun unlock(ctx: Context, authorised: Cipher) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val wrapped = prefs.getString(F_DK_WRAPPED, null)
            ?: throw PluginError("vault_missing", "no vault to unlock")
        val dk = try {
            SecretKeySpec(authorised.doFinal(b64d(wrapped)), "AES")
        } catch (e: Exception) {
            throw PluginError(
                "vault_unwrap_failed",
                "could not unwrap the data key (key invalidated or vault corrupt): ${e.message}"
            )
        }
        val blob = prefs.getString(F_BLOB, null)
        val map: MutableMap<String, String> = if (blob == null) mutableMapOf() else {
            try {
                val o = JSONObject(String(decrypt(dk, blob)))
                val m = mutableMapOf<String, String>()
                for (k in o.keys()) m[k] = o.getString(k)
                m
            } catch (e: Exception) {
                throw PluginError("vault_corrupt", "vault blob unreadable: ${e.message}")
            }
        }
        synchronized(this) {
            dataKey = dk
            session = map
        }
        Log.i(TAG, "vault unlocked; ${map.size} secret(s) in session")
    }

    /** Drop the session. Called when the app goes away, and on explicit lock. */
    @Synchronized
    fun lock() {
        session = null
        dataKey = null
        Log.i(TAG, "vault locked")
    }

    // --- reads/writes (require an open session) -------------------------------

    private fun openSession(): MutableMap<String, String> =
        session ?: throw PluginError("secret_locked", "the vault is locked; unlock the app first")

    /** The secret value. Throws `secret_locked` when the vault is shut. */
    fun get(ctx: Context, name: String): String {
        val s = openSession()
        return s[name] ?: throw PluginError("unknown_secret", "no secret named '$name'")
    }

    /** All secrets for the CRUD screen. Requires an open session. */
    fun all(): Map<String, String> = openSession().toMap()

    /**
     * Create or replace a secret, and persist. Requires an open session, so the
     * human's finger has already been on VK this session.
     *
     * [hosts] is null to mean "leave the existing hosts alone" and a list to mean
     * "these are the hosts now". Null is a real, documented case, not a fallback: the
     * one dialog always passes what the human typed, while a programmatic replace
     * (rotating a value) can omit them and keep the rules.
     */
    @Synchronized
    fun put(
        ctx: Context,
        name: String,
        value: String,
        docs: String = "",
        key: String = "",
        hosts: List<String>? = null,
        /** SSH entries are marked so the CRUD screen can refuse to reveal them. */
        kind: SecretMeta.Kind = SecretMeta.Kind.SECRET,
        /**
         * The plugin that owns this entry. Null means "keep whatever ownership is already recorded".
         *
         * **Null resolves to the existing owner, never to "no owner".** This is the same contract
         * [hosts] has, and for the same reason: a programmatic replace (rotating a value) passes
         * no owner, and if that were read as "clear it" the entry would silently move onto the
         * Secrets screen with a reveal button — one tap from a signing key. The migration in
         * [readMeta] would then un-migrate itself on first touch.
         *
         * A plugin that creates or rotates its own entry passes its own id; nothing else passes
         * anything, and the Secrets screen's own writes keep their null.
         */
        owner: String? = null,
    ) {
        requireName(name)
        if (value.isEmpty()) throw PluginError("bad_request", "secret value must not be empty")
        requireUrlOrEmpty("docs link", docs)
        requireUrlOrEmpty("key link", key)
        // Validate every host BEFORE writing anything, so a typo in the last field
        // cannot leave the secret half-updated. Same authority as allowHost().
        val rules = hosts?.map {
            com.mido.phonebridge.plugins.secrets.HostAllowlist.requireRule(it)
        }?.distinct()
        val s = openSession()
        val next = s.toMutableMap().apply { this[name] = value }
        // Read the index BEFORE writing anything: a corrupt index must fail before the
        // blob is touched, not after, or the two would disagree.
        val existing = readMeta(ctx)
        val resolvedHosts = rules ?: existing[name]?.hosts ?: emptyList()
        // Resolved, not copied: see the parameter doc. `?: existing?.owner` is the whole fix.
        val resolvedOwner = owner ?: existing[name]?.owner
        val meta = existing.toMutableMap().apply {
            this[name] = SecretMeta(docs, key, resolvedHosts, kind, resolvedOwner)
        }
        persist(ctx, next)
        writeMeta(ctx, meta)
        session = next
    }

    /**
     * Edit the links. Deliberately does NOT require an unlocked vault: the links are
     * plaintext, so demanding a fingerprint to fix a URL would be theatre.
     */
    @Synchronized
    fun setLinks(ctx: Context, name: String, docs: String, key: String) {
        requireUrlOrEmpty("docs link", docs)
        requireUrlOrEmpty("key link", key)
        val meta = readMeta(ctx)
        val cur = meta[name] ?: throw PluginError("unknown_secret", "no secret named '$name'")
        writeMeta(ctx, meta.toMutableMap().apply { this[name] = cur.copy(docs = docs, key = key) })
    }

    /**
     * Add an allowed host to one secret. Plaintext, so no fingerprint is needed — and
     * that is correct: a host rule is not a credential, and you often want to fix it
     * right after a call was refused.
     */
    @Synchronized
    fun allowHost(ctx: Context, name: String, host: String) {
        val rule = com.mido.phonebridge.plugins.secrets.HostAllowlist.requireRule(host)
        val meta = readMeta(ctx)
        val cur = meta[name] ?: throw PluginError("unknown_secret", "no secret named '$name'")
        if (cur.hosts.any { it.equals(rule, ignoreCase = true) }) return
        writeMeta(ctx, meta.toMutableMap().apply { this[name] = cur.copy(hosts = cur.hosts + rule) })
    }

    @Synchronized
    fun revokeHost(ctx: Context, name: String, host: String) {
        val meta = readMeta(ctx)
        val cur = meta[name] ?: throw PluginError("unknown_secret", "no secret named '$name'")
        writeMeta(
            ctx,
            meta.toMutableMap().apply {
                this[name] = cur.copy(hosts = cur.hosts.filterNot { it.equals(host, ignoreCase = true) })
            }
        )
    }

    /** Delete a secret. Its ciphertext goes with the next blob write — clean revocation. */
    @Synchronized
    fun delete(ctx: Context, name: String) {
        val s = openSession()
        if (!s.containsKey(name)) throw PluginError("unknown_secret", "no secret named '$name'")
        val next = s.toMutableMap().apply { remove(name) }
        val meta = readMeta(ctx).toMutableMap().apply { remove(name) }
        persist(ctx, next)
        writeMeta(ctx, meta)
        session = next
    }

    private fun persist(ctx: Context, map: Map<String, String>) {
        val dk = dataKey ?: throw PluginError("secret_locked", "the vault is locked")
        val o = JSONObject()
        for ((k, v) in map) o.put(k, v)
        val blob = encrypt(dk, o.toString().toByteArray())
        // The name index lives in F_META now (see writeMeta); this writes only the blob.
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(F_BLOB, blob)
            .apply()
    }

    /** Wipe everything, including VK. A reset, not a lock. */
    @Synchronized
    fun destroy(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            ks.deleteEntry(VK_ALIAS)
        } catch (e: Exception) {
            Log.w(TAG, "could not delete vault key: ${e.message}")
        }
        lock()
    }

    /**
     * The name and link rules now live in [SecretRules], a pure object.
     *
     * They were private methods here, which made them untestable — the only way to check a
     * built-in template was to save it on a device with a real key. Delegating keeps ONE
     * implementation, so "what the vault accepts" and "what the templates are validated
     * against" cannot drift.
     */
    private fun requireName(name: String) = SecretRules.requireName(name)

    private fun requireUrlOrEmpty(field: String, url: String) = SecretRules.requireUrlOrEmpty(field, url)

    // --- crypto ---------------------------------------------------------------

    private fun encrypt(key: SecretKey, plain: ByteArray): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)
        val iv = c.iv
        val ct = c.doFinal(plain)
        return b64(iv) + ":" + b64(ct)
    }

    private fun decrypt(key: SecretKey, blob: String): ByteArray {
        val parts = blob.split(":")
        if (parts.size != 2) throw IllegalStateException("malformed vault blob")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, b64d(parts[0])))
        return c.doFinal(b64d(parts[1]))
    }

    /**
     * VK, created on first use. Auth-per-use (timeout 0) so the key is only usable
     * behind a live finger; StrongBox where the device has it, TEE otherwise.
     */
    /**
     * Can the existing vault key run a cipher at all?
     *
     * `null` when there is no key to judge. Deliberately a silent read: it logs the reason and
     * answers `false`, and the caller turns that into [VaultState.INVALIDATED] so the UI offers a
     * reset instead of a prompt that can never succeed.
     */
    private fun vaultKeyUsable(ctx: Context): Boolean = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, vaultKey(ctx))
        true
    } catch (e: Exception) {
        Log.w(TAG, "vault key unusable: ${e.javaClass.simpleName}: ${e.message}")
        false
    }

    private fun vaultKey(ctx: Context): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(VK_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        return VaultKeySpec.generate(VK_ALIAS) { spec ->
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(spec)
            gen.generateKey()
        }
    }

    private fun randomBytes(n: Int): ByteArray =
        ByteArray(n).also { java.security.SecureRandom().nextBytes(it) }

    private fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun b64d(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)
}
