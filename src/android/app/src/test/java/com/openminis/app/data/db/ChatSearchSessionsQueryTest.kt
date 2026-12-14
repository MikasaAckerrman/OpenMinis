package com.openminis.app.data.db

import org.junit.Assert.assertEquals
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * [W2-47] searchSessions: title hit OR any message hit, one row per session.
 *
 * The query is proved on a real SQLite engine against the SAME constant the
 * DAO annotation uses, so the SQL in the app and here cannot drift. What this
 * does not cover: Room's code generation — compile-time artefact.
 */
class ChatSearchSessionsQueryTest {

    private fun connect(): Connection {
        val url = "jdbc:sqlite::memory:"
        DriverManager.getDriver(url)
        val conn = DriverManager.getConnection(url)
        conn.createStatement().use { s ->
            s.executeUpdate("CREATE TABLE sessions(id TEXT PRIMARY KEY, title TEXT, updated_at INTEGER)")
            s.executeUpdate("CREATE TABLE messages(id TEXT PRIMARY KEY, session_id TEXT, parts_json TEXT)")
            s.executeUpdate("CREATE INDEX idx_messages_session ON messages(session_id)")
        }
        return conn
    }

    private fun insertSession(conn: Connection, id: String, title: String, updatedAt: Long) {
        conn.prepareStatement("INSERT INTO sessions VALUES(?,?,?)").use { p ->
            p.setString(1, id); p.setString(2, title); p.setLong(3, updatedAt); p.executeUpdate()
        }
    }

    private fun insertMessage(conn: Connection, id: String, sessionId: String, json: String) {
        conn.prepareStatement("INSERT INTO messages VALUES(?,?,?)").use { p ->
            p.setString(1, id); p.setString(2, sessionId); p.setString(3, json); p.executeUpdate()
        }
    }

    private fun search(conn: Connection, pattern: String): List<String> {
        conn.prepareStatement(ChatDao.SQL_SEARCH_SESSIONS).use { p ->
            p.setString(1, pattern)
            return p.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString("id")) }
            }
        }
    }

    @Test
    fun `a title hit and a message hit are both returned, ordered by recency, without duplicates`() {
        val conn = connect()
        insertSession(conn, "title-hit", "Python notes", 300)
        insertSession(conn, "msg-hit", "Misc", 200)
        insertSession(conn, "no-hit", "Groceries", 100)
        insertMessage(conn, "m1", "msg-hit", """[{"type":"text","value":"learning python"}]""")
        // A session with MANY matching messages must still appear ONCE — the
        // old DISTINCT-over-join was only deduplicating this.
        repeat(50) { i ->
            insertMessage(conn, "many-$i", "msg-hit", """[{"type":"text","value":"python $i"}]""")
        }

        assertEquals(listOf("title-hit", "msg-hit"), search(conn, "%python%"))
    }

    @Test
    fun `the pattern applies to the whole message payload, like the old LIKE`() {
        val conn = connect()
        insertSession(conn, "s1", "x", 1)
        insertMessage(conn, "m1", "s1", """[{"type":"toolUse","value":{"name":"file_read","description":"reading python"}}]""")
        assertEquals(listOf("s1"), search(conn, "%python%"))
        assertEquals(emptyList<String>(), search(conn, "%absent%"))
    }

    @Test
    fun `sessions without messages still match by title`() {
        val conn = connect()
        insertSession(conn, "solo", "python tuesday", 5)
        assertEquals(listOf("solo"), search(conn, "%python%"))
    }
}
