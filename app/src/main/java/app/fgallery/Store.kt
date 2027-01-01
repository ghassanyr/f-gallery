package app.fgallery

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.fgallery.core.Favourites
import app.fgallery.core.Library
import app.fgallery.core.Remote
import app.fgallery.core.S3
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Everything that is kept on the phone: settings, keys, the last known bucket, thumbnails and favourites. */
class Store private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val files: File = context.filesDir
    val packs = File(files, "packs").apply { mkdirs() }
    val own = File(files, "own").apply { mkdirs() }
    val index = File(files, "index.json.gz")
    val originals = File(context.cacheDir, "originals").apply { mkdirs() }
    private val bucketFile = File(files, "bucket.bin")
    private val favouritesFile = File(files, "favourites.json")

    var endpoint by Text("endpoint", "https://hel1.your-objectstorage.com")
    var bucket by Text("bucket", "")
    var access by Text("access", "")
    var indexTag by Text("indexTag", "")
    var columns: Int
        get() = prefs.getInt("columns", 3)
        set(v) = prefs.edit().putInt("columns", v).apply()
    var cacheGb: Int
        get() = prefs.getInt("cacheGb", 2)
        set(v) = prefs.edit().putInt("cacheGb", v).apply()
    var synced: Long
        get() = prefs.getLong("synced", 0)
        set(v) = prefs.edit().putLong("synced", v).apply()
    /** Whether new photos are uploaded by this app. */
    var backup: Boolean
        get() = prefs.getBoolean("backup", false)
        set(v) = prefs.edit().putBoolean("backup", v).apply()
    /** When everything was last found to be in the bucket. */
    var backedUp: Long
        get() = prefs.getLong("backedUp", 0)
        set(v) = prefs.edit().putLong("backedUp", v).apply()
    var hidden: Set<String>
        get() = prefs.getStringSet("hidden", emptySet())!!.toSet()
        set(v) = prefs.edit().putStringSet("hidden", v).apply()

    private inner class Text(val name: String, val default: String) {
        operator fun getValue(o: Any?, p: Any?): String = prefs.getString(name, default)!!
        operator fun setValue(o: Any?, p: Any?, v: String) = prefs.edit().putString(name, v).apply()
    }

    // The secret key is encrypted with a key that never leaves the phone's secure hardware.
    private fun keystoreKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("bucket", null) as SecretKey?)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("bucket", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    var secret: String
        get() = runCatching {
            val data = Base64.decode(prefs.getString("secret", ""), Base64.NO_WRAP)
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, data, 0, 12))
                doFinal(data, 12, data.size - 12).decodeToString()
            }
        }.getOrDefault("")
        set(v) {
            val data = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, keystoreKey()); iv + doFinal(v.toByteArray()) }
            prefs.edit().putString("secret", Base64.encodeToString(data, Base64.NO_WRAP)).apply()
        }

    @Volatile private var client: S3? = null

    /** Null until the bucket is set up. */
    fun s3(): S3? = client ?: run {
        val key = secret
        if (bucket == "" || access == "" || key == "") null else S3(endpoint, bucket, access, key).also { client = it }
    }

    fun connect(endpoint: String, bucket: String, access: String, secret: String?) {
        if (endpoint != this.endpoint || bucket != this.bucket) forget()
        this.endpoint = endpoint
        this.bucket = bucket
        this.access = access
        if (secret != null) this.secret = secret
        client = null
    }

    /** What was known about another bucket says nothing about the new one. Its favourites stay out of the new one too. */
    private fun forget() {
        bucketFile.delete()
        index.delete()
        favouritesFile.delete()
        File(files, "upload.json").delete()
        prefs.edit().remove("indexTag").remove("backup").remove("backedUp").remove("synced").remove("favouritesPulled").remove("favouritesChanged").apply()
        favourites = Favourites()
    }

    fun loadBucket(): List<Remote> = runCatching {
        DataInputStream(bucketFile.inputStream().buffered(1 shl 16)).use(Library::load)
    }.getOrDefault(emptyList())

    fun saveBucket(remotes: List<Remote>) = replace(bucketFile) { part ->
        DataOutputStream(part.outputStream().buffered(1 shl 16)).use { Library.save(remotes, it) }
    }

    private fun replace(target: File, write: (File) -> Unit) {
        val part = File(target.path + ".part")
        write(part)
        Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    // ------------------------------------------------------------ checksums of files on the phone

    private val sumsFile = File(files, "sums")
    private val sums = java.util.concurrent.ConcurrentHashMap<String, String>().apply {
        if (sumsFile.exists()) sumsFile.forEachLine { line -> if ('\t' in line) put(line.substringAfter('\t'), line.substringBefore('\t')) }
    }

    /** The ETag that a file's content has in the bucket, if it was compared since it last changed. */
    fun sum(path: String, size: Long, modified: Long): String? = sums["$size|$modified|$path"]

    @Synchronized fun setSum(path: String, size: Long, modified: Long, sum: String) {
        if ('\n' in path) return
        sums["$size|$modified|$path"] = sum
        sumsFile.appendText("$sum\t$size|$modified|$path\n")
    }

    // ------------------------------------------------------------ favourites

    /** Used on the main thread only, except where the sync copies it as text. */
    var favourites = runCatching { Favourites.fromJson(favouritesFile.readText()) }.getOrDefault(Favourites())
        private set

    /** The bucket's favourites were read at least once. Before that, nothing may be written over them. */
    var favouritesPulled: Boolean
        get() = prefs.getBoolean("favouritesPulled", false)
        set(v) = prefs.edit().putBoolean("favouritesPulled", v).apply()
    /** Counts changes that the bucket has not got yet. */
    var favouritesChanged: Int
        get() = prefs.getInt("favouritesChanged", 0)
        set(v) = prefs.edit().putInt("favouritesChanged", v).apply()

    fun saveFavourites() {
        favouritesChanged++
        val text = favourites.toJson()
        replace(favouritesFile) { it.writeText(text) }
    }

    companion object {
        @Volatile private var only: Store? = null
        fun get(context: Context) = only ?: synchronized(this) { only ?: Store(context.applicationContext).also { only = it } }
    }
}
