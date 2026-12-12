package com.github.devapro.pttdroid.server
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.io.FileOutputStream
import org.slf4j.LoggerFactory

@Serializable internal data class RuntimePolicyValues(
    val archiveMaxBytes:Long,val archiveDirectMaxBytes:Long,
    val archiveGroupRetentionDays:Int,val archiveDirectRetentionDays:Int,
    val deliveryMaxBytes:Long,val deliveryMaxSeconds:Int,val deliveryRetentionDays:Int,
    val deliveryGroupGraceMinutes:Int,
) {
    fun validate() {
        require(archiveMaxBytes in 1_000_000_000L..10_000_000_000_000L)
        require(archiveDirectMaxBytes in 1_000_000_000L..10_000_000_000_000L)
        require(archiveGroupRetentionDays in 0..3650 && archiveDirectRetentionDays in 0..3650)
        require(deliveryMaxBytes in 100_000_000L..100_000_000_000L)
        require(deliveryMaxSeconds in 1..3600 && deliveryRetentionDays in 1..30 && deliveryGroupGraceMinutes in 0..1440)
    }
    companion object {
        fun from(c:ServerConfig)=RuntimePolicyValues(c.archiveMaxBytes,c.archiveDirectMaxBytes,c.archiveGroupRetentionDays,c.archiveDirectRetentionDays,c.deliveryMaxBytes,c.deliveryMaxSeconds,c.deliveryRetentionDays,c.deliveryGroupGraceMinutes)
    }
}
/** Numeric policy only. Consent, credentials, paths and enablement remain deployment-owned. */
internal class RuntimePolicy(config:ServerConfig,private val file:Path?=null) {
    private val json=Json { encodeDefaults=true;ignoreUnknownKeys=false }
    private val log=LoggerFactory.getLogger("RuntimePolicy")
    @Volatile var current=RuntimePolicyValues.from(config)
        private set
    init {
        if(file!=null && Files.exists(file)) {
            try {
                require(Files.size(file)<=16384)
                current=json.decodeFromString(RuntimePolicyValues.serializer(),Files.readString(file)).also { it.validate() }
            } catch(e:Exception) { log.error("Invalid persistent policy; using deployment defaults",e) }
        }
    }
    @Synchronized fun update(value:RuntimePolicyValues) {
        value.validate()
        val target=checkNotNull(file) { "Policy storage unavailable" }
        Files.createDirectories(target.toAbsolutePath().parent)
        val temp=Files.createTempFile(target.toAbsolutePath().parent,"policy-",".tmp")
        try {
            FileOutputStream(temp.toFile()).use { it.write(json.encodeToString(RuntimePolicyValues.serializer(),value).encodeToByteArray());it.fd.sync() }
            Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
            current=value
        } finally { Files.deleteIfExists(temp) }
    }
}
