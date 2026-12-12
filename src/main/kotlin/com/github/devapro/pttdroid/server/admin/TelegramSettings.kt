package com.github.devapro.pttdroid.server.admin

import com.github.devapro.pttdroid.server.routing.TenantInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.io.FileOutputStream

@Serializable internal data class TelegramStatus(val enabled:Boolean=false,val configured:Boolean=false,val chatId:String="",val events:Set<String> = emptySet())
@Serializable internal data class TelegramUpdate(val enabled:Boolean,val token:String?=null,val chatId:String,val events:Set<String>,val clearToken:Boolean=false)
@Serializable internal data class AdminOverview(val tenants:List<TenantInfo>,val archiveEnabled:Boolean,val deliveryEnabled:Boolean,val telegram:TelegramStatus,val build:ServerBuildInfo = ServerBuild.info)
@Serializable private data class StoredTelegram(val enabled:Boolean=false,val encryptedToken:String="",val chatId:String="",val events:Set<String> = emptySet())

/** Token encrypted at rest using a key derived from the existing high entropy deployment secret.
 * Never return the token to the browser. No exception containing a Telegram URI may escape. */
internal class TelegramSettings(root:Path,secret:String) {
    private val file=root.resolve("telegram-settings.json").toAbsolutePath()
    private val json=Json { encodeDefaults=true }
    private val key=SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(("PTT-telegram-v1:"+secret).encodeToByteArray()),"AES")
    private val random=SecureRandom()
    private val allowed=setOf("update","build","backup","rollback","restart","storage","release")
    private var value=try {
        if(Files.exists(file)) {
            require(Files.size(file)<=16384)
            json.decodeFromString(StoredTelegram.serializer(),Files.readString(file))
        } else StoredTelegram()
    } catch(_:Exception) {
        org.slf4j.LoggerFactory.getLogger("TelegramSettings").warn("Telegram settings unavailable; notifications disabled")
        StoredTelegram()
    }
    private var lastTest=0L
    private fun encrypt(token:String):String {
        val nonce=ByteArray(12).also(random::nextBytes)
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE,key,GCMParameterSpec(128,nonce))
        return Base64.getEncoder().encodeToString(nonce+c.doFinal(token.encodeToByteArray()))
    }
    private fun decrypt(token:String):String {
        val bytes=Base64.getDecoder().decode(token)
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,bytes.copyOfRange(0,12)))
        return c.doFinal(bytes.copyOfRange(12,bytes.size)).decodeToString()
    }
    @Synchronized fun status()=TelegramStatus(value.enabled,value.encryptedToken.isNotEmpty(),value.chatId,value.events)
    @Synchronized fun update(req:TelegramUpdate) {
        require(req.events.all { it in allowed })
        require(req.chatId.isEmpty() || req.chatId.matches(Regex("-?[0-9]{1,20}")))
        val token=req.token?.trim()?.takeIf { it.isNotEmpty() }
        require(token==null || token.matches(Regex("[0-9]{5,20}:[A-Za-z0-9_-]{20,100}")))
        val encrypted=if(req.clearToken) "" else token?.let(::encrypt) ?: value.encryptedToken
        require(!req.enabled || (encrypted.isNotEmpty() && req.chatId.isNotEmpty()))
        val next=StoredTelegram(req.enabled,encrypted,req.chatId,req.events)
        Files.createDirectories(file.parent)
        val tmp=Files.createTempFile(file.parent,".telegram-",".tmp")
        try {
            FileOutputStream(tmp.toFile()).use { it.write(json.encodeToString(StoredTelegram.serializer(),next).encodeToByteArray());it.fd.sync() }
            Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
            value=next
        } finally { Files.deleteIfExists(tmp) }
    }
    fun test():Boolean {
        val snapshot=synchronized(this) {
            val now=System.currentTimeMillis()
            if(now-lastTest<10_000 || value.encryptedToken.isEmpty() || value.chatId.isEmpty()) return false
            lastTest=now
            value
        }
        return try {
            val token=decrypt(snapshot.encryptedToken)
            val client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()
            val body=json.encodeToString(kotlinx.serialization.builtins.MapSerializer(String.serializer(),String.serializer()),mapOf("chat_id" to snapshot.chatId,"text" to "PTT MONITOR — Telegram test OK"))
            val request=HttpRequest.newBuilder(URI.create("https://api.telegram.org/bot"+token+"/sendMessage")).timeout(Duration.ofSeconds(10)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build()
            client.send(request,HttpResponse.BodyHandlers.discarding()).statusCode()==200
        } catch(_:Exception) { false }
    }
}
