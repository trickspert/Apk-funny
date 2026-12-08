package io.github.trickspert.ubuntudesk.shell

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class AppEntry(
    val id: String, val name: String, val generic: String, val categories: String,
    val keywords: List<String>, val icon: Bitmap?,
)

data class WinEntry(
    val xid: Long, val title: String, val app: String, val cls: String,
    val frame: Rect, val client: Rect, val minimized: Boolean, val maximized: Boolean,
    val active: Boolean, val z: Int,
) {
    /** The title bar in framebuffer pixels (frame top down to the client area). */
    val titleBar: Rect get() = Rect(frame.left, frame.top, frame.right, maxOf(frame.top, client.top))
}

data class MenuEntry(
    val id: Int, val label: String, val enabled: Boolean, val visible: Boolean, val separator: Boolean,
    val toggle: String, val state: Int, val submenu: Boolean, val shortcut: String, val children: List<MenuEntry>,
)

data class Notice(
    val nid: Long, val app: String, val summary: String, val body: String, val icon: Bitmap?,
    val actions: List<Pair<String, String>>, val timeoutMs: Int, val urgency: Int,
)

/** Parses agent messages (pure; the icon decoder is injected so tests run on the JVM). */
object AgentProtocol {
    fun apps(o: JSONObject, icon: (String?) -> Bitmap?): List<AppEntry> {
        val a = o.optJSONArray("apps") ?: return emptyList()
        return (0 until a.length()).map { i ->
            val e = a.getJSONObject(i)
            AppEntry(e.optString("id"), e.optString("name"), e.optString("generic"), e.optString("cat"),
                e.optJSONArray("kw")?.let { k -> (0 until k.length()).map { k.optString(it) } } ?: emptyList(),
                icon(e.optString("icon").takeIf { it.isNotEmpty() && it != "null" }))
        }
    }

    fun windows(o: JSONObject): List<WinEntry> {
        val a = o.optJSONArray("list") ?: return emptyList()
        return (0 until a.length()).map { i ->
            val e = a.getJSONObject(i)
            val x = e.optInt("x"); val y = e.optInt("y")
            WinEntry(e.optLong("xid"), e.optString("title"), e.optString("app"), e.optString("cls"),
                Rect(x, y, x + e.optInt("w"), y + e.optInt("h")),
                Rect(e.optInt("cx"), e.optInt("cy"), e.optInt("cx") + e.optInt("cw"), e.optInt("cy") + e.optInt("ch")),
                e.optBoolean("min"), e.optBoolean("max"), e.optBoolean("active"), e.optInt("z"))
        }
    }

    fun menu(a: JSONArray?): List<MenuEntry> {
        if (a == null) return emptyList()
        return (0 until a.length()).map { i ->
            val e = a.getJSONObject(i)
            MenuEntry(e.optInt("id"), e.optString("label"), e.optBoolean("enabled", true), e.optBoolean("visible", true),
                e.optString("type") == "separator", e.optString("toggle"), e.optInt("state", -1),
                e.optBoolean("submenu"), e.optString("shortcut"), menu(e.optJSONArray("children")))
        }
    }

    fun notice(o: JSONObject, icon: (String?) -> Bitmap?): Notice {
        val acts = o.optJSONArray("actions")
        val pairs = if (acts == null) emptyList() else (0 until acts.length()).mapNotNull { i ->
            acts.optJSONArray(i)?.let { it.optString(0) to it.optString(1) }
        }
        return Notice(o.optLong("nid"), o.optString("app"), o.optString("summary"), o.optString("body"),
            icon(o.optString("icon").takeIf { it.isNotEmpty() && it != "null" }), pairs,
            o.optInt("timeout", -1), o.optInt("urgency", 1))
    }
}

interface AgentListener {
    fun onAgentConnected(browser: String) {}
    fun onAgentLost() {}
    fun onApps(apps: List<AppEntry>) {}
    fun onAppsChanged() {}
    fun onWindows(active: Long, appName: String, list: List<WinEntry>) {}
    fun onMenu(xid: Long, parent: Int?, items: List<MenuEntry>) {}
    fun onNotify(n: Notice) {}
    fun onNotifyClosed(nid: Long) {}
    /** A link opened inside Linux, for the built-in browser. */
    fun onOpenUrl(url: String) {}
}

/**
 * Connection to ud-agent.py inside the session over its Unix socket (in the app's private
 * storage). Reconnects by itself; callbacks arrive on the main thread.
 */
class AgentClient(private val socketFile: File, private val listener: AgentListener) {
    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "agent-writer").apply { isDaemon = true } }
    private val rid = AtomicInteger(100)
    private val pending = HashMap<Int, (JSONObject) -> Unit>()
    @Volatile private var out: OutputStream? = null
    @Volatile private var socket: LocalSocket? = null
    @Volatile private var running = true
    @Volatile var connected = false; private set
    var iconSize = 128

    private val thread = Thread({ loop() }, "agent-reader").apply { isDaemon = true }

    fun start() { thread.start() }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: Exception) {}
        writer.shutdownNow()
    }

    private fun loop() {
        while (running) {
            if (!socketFile.exists()) { Thread.sleep(400); continue }
            val s = LocalSocket()
            try {
                s.connect(LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                socket = s
                out = s.outputStream
                connected = true
                send(JSONObject().put("cmd", "hello"))
                send(JSONObject().put("cmd", "apps").put("size", iconSize))
                val r = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8), 1 shl 16)
                while (running) {
                    val line = r.readLine() ?: break
                    if (line.isBlank()) continue
                    try { dispatch(JSONObject(line)) } catch (e: Exception) { android.util.Log.w("Agent", "bad message", e) }
                }
            } catch (_: Exception) {
            } finally {
                connected = false
                out = null
                try { s.close() } catch (_: Exception) {}
                if (running) main.post { listener.onAgentLost() }
            }
            if (running) Thread.sleep(700)
        }
    }

    private fun decodeIcon(b64: String?): Bitmap? = try {
        if (b64 == null) null else Base64.decode(b64, Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    } catch (_: Exception) { null }

    private fun dispatch(o: JSONObject) {
        val r = if (o.has("rid") && !o.isNull("rid")) o.optInt("rid") else null
        if (r != null) {
            val cb = synchronized(pending) { pending.remove(r) }
            if (cb != null) { main.post { cb(o) }; if (o.optString("ev") != "menu") return }
        }
        when (o.optString("ev")) {
            "hello" -> { val b = o.optString("browser"); main.post { listener.onAgentConnected(b) } }
            "apps" -> { val a = AgentProtocol.apps(o, ::decodeIcon); main.post { listener.onApps(a) } }
            "apps_changed" -> main.post { listener.onAppsChanged() }
            "windows" -> {
                val l = AgentProtocol.windows(o); val act = o.optLong("active"); val name = o.optString("app_name")
                main.post { listener.onWindows(act, name, l) }
            }
            "menu" -> {
                val items = AgentProtocol.menu(o.optJSONArray("items"))
                val parent = if (o.has("parent")) o.optInt("parent") else null
                val xid = o.optLong("xid")
                main.post { listener.onMenu(xid, parent, items) }
            }
            "notify" -> { val n = AgentProtocol.notice(o, ::decodeIcon); main.post { listener.onNotify(n) } }
            "open_url" -> { val u = o.optString("url"); if (u.isNotEmpty()) main.post { listener.onOpenUrl(u) } }
            "notify_closed" -> { val nid = o.optLong("nid"); main.post { listener.onNotifyClosed(nid) } }
        }
    }

    fun send(o: JSONObject) {
        val line = (o.toString() + "\n").toByteArray(Charsets.UTF_8)
        try {
            writer.execute {
                try { out?.apply { write(line); flush() } } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    /** Sends a request whose reply is delivered to [cb] on the main thread. */
    fun request(o: JSONObject, cb: (JSONObject) -> Unit) {
        val id = rid.incrementAndGet()
        synchronized(pending) { pending[id] = cb }
        send(o.put("rid", id))
    }

    fun cmd(name: String, vararg kv: Pair<String, Any?>) {
        val o = JSONObject().put("cmd", name)
        for ((k, v) in kv) o.put(k, v)
        send(o)
    }

    fun icon(name: String, size: Int, cb: (Bitmap?) -> Unit) =
        request(JSONObject().put("cmd", "icon").put("name", name).put("size", size)) { o ->
            cb(decodeIcon(o.optString("png").takeIf { it.isNotEmpty() && it != "null" }))
        }

    fun searchFiles(q: String, cb: (List<Triple<String, String, Bitmap?>>) -> Unit) =
        request(JSONObject().put("cmd", "search").put("q", q)) { o ->
            val a = o.optJSONArray("files") ?: JSONArray()
            cb((0 until a.length()).map { i ->
                val f = a.getJSONObject(i)
                Triple(f.optString("path"), f.optString("name"), decodeIcon(f.optString("icon").takeIf { it.isNotEmpty() && it != "null" }))
            })
        }
}
