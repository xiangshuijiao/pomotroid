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
    fun searchUsesOwnUnfinishedFilterAndReadablePaginatedSummariesWithoutTempoToken() {
        val client = TempoClient(RuntimeEnvironment.getApplication())
        val cfg = TempoConfig(jiraEmail = "user", jiraToken = "jira")
        withSearchServer(listOf(
            200 to """{"issues":[{"key":"ABC-123","fields":{"summary":"修复任务选择功能","status":{"name":"In Progress"}}}],"isLast":false,"nextPageToken":"page +/=?&"}""",
            200 to """{"issues":[]}""",
        )) { api, queries ->
            val first = runBlocking { client.searchMyIssuesTo(cfg, jiraApi = api) }
            assertEquals(JiraIssue("ABC-123", "修复任务选择功能", "In Progress"), first.issues.single())
            assertEquals("page +/=?&", first.nextPageToken)
            val last = runBlocking { client.searchMyIssuesTo(cfg, first.nextPageToken, api) }
            assertTrue(last.issues.isEmpty())
            assertNull(last.nextPageToken)
            assertFalse(queries[0].containsKey("nextPageToken"))
            assertEquals("page +/=?&", queries[1]["nextPageToken"])
        }
    }

    @Test
    fun searchReportsAuthRedirectMalformedResponseAndInvalidPagination() {
        val client = TempoClient(RuntimeEnvironment.getApplication())
        val cfg = TempoConfig(jiraEmail = "user", jiraToken = "jira")
        val tokens = listOf("denied", "redirect", "invalid", "repeat", "missing", "unreadable")
        withSearchServer(listOf(
            401 to """{"error":"SECRET_BODY"}""",
            302 to "{}",
            200 to """{"issues":"SECRET_BODY"}""",
            200 to """{"issues":[],"isLast":false,"nextPageToken":"repeat"}""",
            200 to """{"issues":[],"isLast":false}""",
            200 to """{"issues":[{"key":"ABC-1","fields":{"summary":" ","status":{"name":"Open"}}}]}""",
        )) { api, queries ->
            val expected = listOf("HTTP 401", "HTTP 302", "响应无效", "分页", "分页", "摘要")
            tokens.forEachIndexed { i, token ->
                val error = assertThrows(IOException::class.java) {
                    runBlocking { client.searchMyIssuesTo(cfg, token, api) }
                }
                assertTrue(error.message, error.message!!.contains(expected[i]))
                assertFalse(error.message!!.contains("SECRET_BODY"))
            }
            assertThrows(IOException::class.java) {
                runBlocking { client.searchMyIssuesTo(TempoConfig(), jiraApi = api) }
            }
            assertThrows(IOException::class.java) {
                runBlocking { client.searchMyIssuesTo(cfg, "", api) }
            }
            assertEquals(tokens.size, queries.size)
        }
    }

    private fun withSearchServer(
        responses: List<Pair<Int, String>>,
        block: (String, List<Map<String, String>>) -> Unit,
    ) {
        val listener = ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"))
        listener.soTimeout = 10_000
        val queries = java.util.concurrent.CopyOnWriteArrayList<Map<String, String>>()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val server = Thread {
            try {
                for ((status, response) in responses) {
                    listener.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val reader = socket.getInputStream().bufferedReader()
                        val request = reader.readLine().split(" ")
                        assertEquals("GET", request[0])
                        val uri = java.net.URI("http://localhost${request[1]}")
                        assertEquals("/rest/api/3/search/jql", uri.path)
                        val query = uri.rawQuery.split("&").associate {
                            val pair = it.split("=", limit = 2)
                            pair[0] to java.net.URLDecoder.decode(pair[1], "UTF-8")
                        }
                        assertEquals("assignee = currentUser() AND statusCategory != Done ORDER BY updated DESC", query["jql"])
                        assertEquals("summary,status", query["fields"])
                        assertEquals("50", query["maxResults"])
                        queries.add(query)
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine()
                            if (line.isEmpty()) break
                            val pair = line.split(":", limit = 2)
                            headers[pair[0].lowercase()] = pair[1].trim()
                        }
                        assertEquals("Basic dXNlcjpqaXJh", headers["authorization"])
                        val bytes = response.toByteArray(Charsets.UTF_8)
                        val location = if (status == 302) "Location: /rest/api/3/search/jql?nextPageToken=denied\r\n" else ""
                        val header = "HTTP/1.1 $status Test\r\n${location}Content-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().write(header.toByteArray(Charsets.UTF_8))
                        socket.getOutputStream().write(bytes)
                    }
                }
            } catch (e: Throwable) {
                failure.set(e)
            } finally { listener.close() }
        }
        val port = listener.localPort
        server.start()
        try {
            block("http://127.0.0.1:$port", queries)
            server.join(10_000)
            assertFalse(server.isAlive)
            failure.get()?.let { throw AssertionError("Mock Jira server failed", it) }
        } finally {
            listener.close()
            server.join(1_000)
        }
    }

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
