package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.plugins.pttModule
import com.github.devapro.pttdroid.server.admin.TelegramSettings
import com.github.devapro.pttdroid.server.admin.TelegramUpdate
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import kotlin.test.*

class WebAdminTest {
    @Test fun admin_without_archive_requires_shared_login_and_csrf() {
        val root=Files.createTempDirectory("web-admin")
        val token="b".repeat(64)
        try {
            testApplication {
                application { pttModule(testConfig(accessToken="legacy").copy(multiTenantEnabled=true,tenantDataDir=root.toString(),superAdminToken=token,adminPassword="004211")) }
                val page=client.get("/admin/")
                assertEquals(200,page.status.value)
                assertTrue(page.bodyAsText().contains("href=\"/admin/icon.svg\""))
                val icon=client.get("/admin/icon.svg")
                assertEquals(200,icon.status.value)
                assertEquals("image/svg+xml",icon.headers[HttpHeaders.ContentType])
                assertTrue(icon.bodyAsText().contains("<svg"))
                assertEquals(401,client.get("/admin/api/overview").status.value)
                assertEquals(403,client.post("/archive/api/login").status.value)
                val login=client.post("/archive/api/login") {
                    header("X-PTT-Archive-Request","1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"token":"$token","pin":"004211","name":"test"}""")
                }
                assertEquals(204,login.status.value)
                val cookies=login.headers.getAll(HttpHeaders.SetCookie).orEmpty().filter { it.startsWith("ptt_admin_") }.joinToString("; ") { it.substringBefore(';') }
                assertTrue(cookies.contains("ptt_admin_session="))
                val overview=client.get("/admin/api/overview"){header(HttpHeaders.Cookie,cookies)}
                assertEquals(200,overview.status.value)
                val build=kotlinx.serialization.json.Json.decodeFromString<com.github.devapro.pttdroid.server.admin.AdminOverview>(overview.bodyAsText()).build
                assertEquals("2.4.3-rc1",build.version)
                assertEquals(System.getenv("GITHUB_SHA") ?: "unknown",build.revision)
                assertEquals(200,client.get("/archive/api/policy"){header(HttpHeaders.Cookie,cookies)}.status.value)
                assertEquals(401,client.get("/admin/api/tenants/family/devices").status.value)
                assertEquals(403,client.post("/admin/api/tenants"){header(HttpHeaders.Cookie,cookies)}.status.value)
                val created=client.post("/admin/api/tenants"){
                    header(HttpHeaders.Cookie,cookies);header("X-PTT-Archive-Request","1")
                    contentType(ContentType.Application.Json);setBody("""{"name":"Test web"}""")
                }
                assertEquals(200,created.status.value)
                val id=kotlinx.serialization.json.Json.decodeFromString<com.github.devapro.pttdroid.server.routing.TenantInfo>(created.bodyAsText()).id
                val channels=client.get("/admin/api/tenants/$id/channels"){header(HttpHeaders.Cookie,cookies)}
                assertEquals(200,channels.status.value)
                val catalog=kotlinx.serialization.json.Json.decodeFromString<com.github.devapro.pttdroid.server.routing.ChannelCatalog>(channels.bodyAsText())
                assertEquals(20,catalog.channels.size)
                assertEquals(listOf(com.github.devapro.pttdroid.server.routing.ChannelInfo(1,"Canale 1")),catalog.channels.filter { it.enabled })
                val invite=client.post("/admin/api/tenants/$id/invites"){
                    header(HttpHeaders.Cookie,cookies);header("X-PTT-Archive-Request","1")
                    contentType(ContentType.Application.Json);setBody("""{"name":"Test member","role":"MEMBER"}""")
                }
                assertEquals(200,invite.status.value)
                val issued=kotlinx.serialization.json.Json.decodeFromString<com.github.devapro.pttdroid.server.routing.IssuedUserInvite>(invite.bodyAsText()).invite
                assertEquals(8,issued.code.length)
                val listed=client.get("/admin/api/tenants/$id/invites"){header(HttpHeaders.Cookie,cookies)}
                assertEquals(200,listed.status.value)
                assertFalse(listed.bodyAsText().contains(issued.code))
                assertEquals(204,client.delete("/admin/api/tenants/$id/invites/${issued.id}"){header(HttpHeaders.Cookie,cookies);header("X-PTT-Archive-Request","1")}.status.value)
                assertEquals(400,client.delete("/admin/api/tenants/family"){header(HttpHeaders.Cookie,cookies);header("X-PTT-Archive-Request","1")}.status.value)
                assertEquals(204,client.delete("/admin/api/tenants/$id"){header(HttpHeaders.Cookie,cookies);header("X-PTT-Archive-Request","1")}.status.value)
                assertEquals(403,client.put("/admin/api/telegram"){header(HttpHeaders.Cookie,cookies)}.status.value)
                val bot="123456:abcdefghijklmnopqrstuv"
                val update=client.put("/admin/api/telegram"){
                    header(HttpHeaders.Cookie,cookies);header("X-PTT-Archive-Request","1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"enabled":true,"token":"$bot","chatId":"123","events":["update"]}""")
                }
                assertEquals(200,update.status.value)
                assertFalse(update.bodyAsText().contains(bot))
                assertFalse(Files.readString(root.resolve("telegram-settings.json")).contains(bot))
                assertEquals(204,client.post("/archive/api/logout"){header(HttpHeaders.Cookie,cookies);header("X-PTT-Archive-Request","1")}.status.value)
                assertEquals(401,client.get("/admin/api/overview"){header(HttpHeaders.Cookie,cookies)}.status.value)
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun telegram_settings_survive_restart_and_can_be_cleared() {
        val root=Files.createTempDirectory("telegram")
        try {
            val secret="c".repeat(64)
            val s=TelegramSettings(root,secret)
            s.update(TelegramUpdate(true,"123456:abcdefghijklmnopqrstuv","-123",setOf("backup")))
            val restored=TelegramSettings(root,secret)
            assertTrue(restored.status().configured)
            assertTrue(restored.status().enabled)
            assertEquals(setOf("backup"),restored.status().events)
            restored.update(TelegramUpdate(false,null,"",emptySet(),true))
            assertFalse(TelegramSettings(root,secret).status().configured)
        } finally { root.toFile().deleteRecursively() }
    }
}
