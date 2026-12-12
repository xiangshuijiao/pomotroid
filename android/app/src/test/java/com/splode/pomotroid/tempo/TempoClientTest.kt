package com.splode.pomotroid.tempo

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.ZonedDateTime
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class TempoClientTest {
    @Test
    fun payloadUsesConfiguredDurationAndLocalStartAcrossMidnight() {
        val at = ZonedDateTime.now().withHour(23).withMinute(50).withSecond(0).toEpochSecond()
        val body = TempoClient.payload("Task", 123, "account", at, 2700)
        assertEquals(2700, body.getInt("timeSpentSeconds"))
        assertEquals("23:50:00", body.getString("startTime"))
        assertEquals(ZonedDateTime.now().toLocalDate().toString(), body.getString("startDate"))
        assertEquals(123, body.getLong("issueId"))
        assertEquals("Task", body.getString("description"))
    }

    @Test
    fun issueAndJiraUrlRejectEmptyOrUnsafeInput() {
        assertEquals("ABC-123", TempoClient.validateIssue(" abc-123 "))
        assertEquals("123456", TempoClient.validateIssue("123456"))
        for (issue in listOf("", "0", "ABC", "ABC-1/evil")) {
            assertThrows(IllegalArgumentException::class.java) { TempoClient.validateIssue(issue) }
        }
        for (url in listOf("http://example.com", "https://user:secret@example.com", "https://example.com/path")) {
            assertThrows(IllegalArgumentException::class.java) { TempoClient.validateJiraUrl(url) }
        }
    }

    @Test
    fun journalSurvivesClientRecreationAndBlocksDuplicatePost() {
        val context = RuntimeEnvironment.getApplication()
        val client = TempoClient(context)
        client.clearJournal()
        client.writeJournal(TempoJournal("Task", "123", 1, accountId = "test", durationSecs = 2100))
        assertThrows(IOException::class.java) {
            TempoClient.receipt(TempoClient(context).readJournal()!!, "Task", "123", 1, "test", 2100)
        }
        client.writeJournal(TempoJournal("Task", "123", 1, 42, "test", 2100))
        val restored = TempoClient(context).readJournal()!!
        assertEquals(42, TempoClient.receipt(restored, "Task", "123", 1, "test", 2100))
        assertThrows(IOException::class.java) {
            TempoClient.receipt(restored, "Other", "123", 2, "test", 2100)
        }
        assertThrows(IOException::class.java) {
            TempoClient.receipt(restored, "Task", "123", 1, "other", 2100)
        }
        assertThrows(IOException::class.java) {
            TempoClient.receipt(restored, "Task", "123", 1, "test", 2700)
        }
        client.clearJournal()
    }

    @Test
    fun realHttpRequestUsesBearerAndDurableJournalPreventsRepost() {
        val client = TempoClient(RuntimeEnvironment.getApplication())
        client.clearJournal()
        val requests = AtomicInteger()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val listener = ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"))
        listener.soTimeout = 10_000
        val server = Thread {
            try {
                repeat(6) {
                    listener.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        val requestLine = reader.readLine()
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine()
                            if (line.isEmpty()) break
                            val parts = line.split(":", limit = 2)
                            headers[parts[0].lowercase()] = parts[1].trim()
                        }
                        val isWorklog = requestLine == "POST /worklogs HTTP/1.1"
                        assertEquals(if (isWorklog) "Bearer test" else "Basic dXNlcjpqaXJh", headers["authorization"])
                        if (!isWorklog) assertEquals("GET /rest/api/3/myself HTTP/1.1", requestLine)
                        val chars = CharArray(headers["content-length"]?.toInt() ?: 0)
                        var read = 0
                        while (read < chars.size) {
                            val count = reader.read(chars, read, chars.size - read)
                            if (count < 0) throw IOException("Unexpected EOF")
                            read += count
                        }
                        if (isWorklog) {
                        val body = JSONObject(String(chars))
                        assertEquals(2700, body.getInt("timeSpentSeconds"))
                        assertEquals("account", body.getString("authorAccountId"))
                        assertEquals(123, body.getLong("issueId"))
                        assertEquals("Task", body.getString("description"))
                        }
                        val index = if (isWorklog) requests.getAndIncrement() else -1
                        val response = if (!isWorklog) """{"accountId":"account"}"""
                            else if (index == 0) """{"tempoWorklogId":42}""" else """{"invalid":true}"""
                        val status = if (isWorklog) "201 Created" else "200 OK"
                        socket.getOutputStream().write(
                            ("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${response.length}\r\nConnection: close\r\n\r\n$response")
                                .toByteArray(Charsets.UTF_8),
                        )
                    }
                }
            } catch (e: Throwable) {
                failure.set(e)
            } finally { listener.close() }
        }
        server.start()
        try {
            val cfg = TempoConfig(token = "test", accountId = "wrong-manual-id", jiraEmail = "user", jiraToken = "jira")
            val at = System.currentTimeMillis() / 1000
            val api = "http://127.0.0.1:${listener.localPort}"
            assertEquals(42, runBlocking { client.submitTo(cfg, "Task", "123", at, 2700, api, api) })
            assertEquals(42, runBlocking { client.submitTo(cfg, "Task", "123", at, 2700, api, api) })
            client.clearJournal()
            repeat(2) {
                assertThrows(IOException::class.java) {
                    runBlocking { client.submitTo(cfg, "Task", "123", at + 1, 2700, api, api) }
                }
            }
            server.join(10_000)
            assertFalse(server.isAlive)
            failure.get()?.let { throw AssertionError("Mock HTTP server failed", it) }
            assertEquals(2, requests.get())
        } finally {
            listener.close()
            server.join(1_000)
            client.clearJournal()
        }
    }
}
