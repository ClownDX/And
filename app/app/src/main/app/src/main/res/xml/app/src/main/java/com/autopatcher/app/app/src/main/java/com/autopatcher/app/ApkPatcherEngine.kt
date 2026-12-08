package com.autopatcher.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.android.apksig.ApkSigner
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

object ApkPatcherEngine {

    private const val KEY_ALIAS = "autopatcher_signing_key"

    fun patchAndInstall(
        context: Context,
        sourceApkPath: String,
        packageName: String,
        cloneApp: Boolean,
        onStatus: (String) -> Unit
    ) {
        val workDir = File(context.cacheDir, "patch_work").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val unsignedApk = File(workDir, "unsigned.apk")
        val signedApk = File(workDir, "signed.apk")

        onStatus("APK ഫയൽ വായിക്കുന്നു...")
        val descBytes = context.resources.openRawResource(R.xml.automotive_app_desc).readBytes()

        ZipFile(File(sourceApkPath)).use { zipIn ->
            ZipOutputStream(FileOutputStream(unsignedApk)).use { zipOut ->
                val entries = zipIn.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name

                    if (name.startsWith("META-INF/") &&
                        (name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") || name == "META-INF/MANIFEST.MF")
                    ) {
                        continue
                    }

                    val rawBytes = zipIn.getInputStream(entry).readBytes()
                    val finalBytes = if (name == "AndroidManifest.xml") {
                        onStatus(if (cloneApp) "Clone (.aa) & Android Auto മെറ്റാഡാറ്റ ചേർക്കുന്നു..." else "Android Auto മെറ്റാഡാറ്റ ചേർക്കുന്നു...")
                        BinaryXmlEditor.patchManifest(rawBytes, 0x7f010000, packageName, cloneApp)
                    } else {
                        rawBytes
                    }

                    val newEntry = ZipEntry(name)
                    if (entry.method == ZipEntry.STORED) {
                        newEntry.method = ZipEntry.STORED
                        newEntry.size = finalBytes.size.toLong()
                        newEntry.compressedSize = finalBytes.size.toLong()
                        val crc = CRC32().apply { update(finalBytes) }
                        newEntry.crc = crc.value
                    }
                    zipOut.putNextEntry(newEntry)
                    zipOut.write(finalBytes)
                    zipOut.closeEntry()
                }

                val autoEntry = ZipEntry("res/xml/automotive_app_desc.xml")
                zipOut.putNextEntry(autoEntry)
                zipOut.write(descBytes)
                zipOut.closeEntry()
            }
        }

        onStatus("പുതിയ ഡിജിറ്റൽ സിഗ്നേച്ചർ (Re-sign) നൽകുന്നു...")
        val (privateKey, cert) = getOrCreateSigningKey()

        val signerConfig = ApkSigner.SignerConfig.Builder(
            "AutoPatcher",
            privateKey,
            listOf(cert)
        ).build()

        ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(unsignedApk)
            .setOutputApk(signedApk)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .build()
            .sign()

        onStatus("ഇൻസ്റ്റാൾ ചെയ്യാൻ തയ്യാറെടുക്കുന്നു...")
        installApkSession(context, signedApk)
    }

    private fun getOrCreateSigningKey(): Pair<PrivateKey, X509Certificate> {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setKeySize(2048)
                .build()
            kpg.initialize(spec)
            kpg.generateKeyPair()
        }
        val entry = keyStore.getEntry(KEY_ALIAS, null) as KeyStore.PrivateKeyEntry
        return Pair(entry.privateKey, entry.certificate as X509Certificate)
    }

    private fun installApkSession(context: Context, apkFile: File) {
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = packageInstaller.createSession(params)
        val session = packageInstaller.openSession(sessionId)

        FileInputStream(apkFile).use { input ->
            session.openWrite("patched_app", 0, apkFile.length()).use { output ->
                input.copyTo(output)
                session.fsync(output)
            }
        }

        val intent = Intent(context, InstallReceiver::class.java)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            sessionId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        session.commit(pendingIntent.intentSender)
        session.close()
    }
}
