package com.phonenas

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors

class NasServer(private val root: File, private val port: Int, user: String, pass: String) {
    private val cred = "$user:$pass".toByteArray(Charsets.UTF_8)
    private var ss: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false

    fun start() {
        root.mkdirs()
        val s = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) }
        ss = s
        running = true
        Thread {
            while (running) {
                try {
                    val c = s.accept()
                    pool.execute { handle(c) }
                } catch (e: Exception) {
                    if (!running) break
                }
            }
        }.start()
    }

    fun stop() {
        running = false
        try { ss?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    // ---------- helpers ----------
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun encPath(p: String) = p.split("/").joinToString("/") { enc(it) }
    private fun dec(s: String) = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    private fun jstr(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("<", "\\u003c").replace("\n", " ") + "\""

    private fun resolve(rel: String): File? {
        val r = root.canonicalFile
        val f = File(r, rel.trimStart('/')).canonicalFile
        return if (f == r || f.path.startsWith(r.path + File.separator)) f else null
    }

    private fun mime(n: String): String = when (n.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "3gp" -> "video/3gpp"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain; charset=utf-8"
        else -> "application/octet-stream"
    }

    private fun msg(c: Int) = when (c) {
        200 -> "OK"; 206 -> "Partial Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        404 -> "Not Found"; 405 -> "Method Not Allowed"; 416 -> "Range Not Satisfiable"; else -> "Error"
    }

    private fun hdr(out: OutputStream, code: Int, h: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 $code ${msg(code)}\r\n")
        h.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun send(out: OutputStream, code: Int, body: ByteArray, type: String, extra: Map<String, String> = emptyMap()) {
        val m = linkedMapOf("Content-Type" to type, "Content-Length" to body.size.toString())
        m.putAll(extra)
        hdr(out, code, m)
        out.write(body)
    }

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = i.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == 10) break
            if (b != 13) sb.append(b.toChar())
            if (sb.length > 16384) return null
        }
        return sb.toString()
    }

    private fun drain(inp: InputStream, n: Long) {
        var left = n
        val buf = ByteArray(65536)
        while (left > 0) {
            val r = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) break
            left -= r
        }
    }

    // ---------- connection ----------
    private fun handle(c: Socket) {
        try {
            c.soTimeout = 60000
            val inp = BufferedInputStream(c.getInputStream(), 65536)
            val out = BufferedOutputStream(c.getOutputStream(), 65536)
            while (true) {
                val line = readLine(inp) ?: break
                if (line.isEmpty()) continue
                val parts = line.split(" ")
                if (parts.size < 2) break
                val h = HashMap<String, String>()
                while (true) {
                    val l = readLine(inp) ?: return
                    if (l.isEmpty()) break
                    val i = l.indexOf(':')
                    if (i > 0) h[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }
                val keep = route(parts[0], parts[1], h, inp, out)
                out.flush()
                if (!keep) break
            }
        } catch (_: Exception) {
        } finally {
            try { c.close() } catch (_: Exception) {}
        }
    }

    private fun route(method: String, target: String, h: Map<String, String>, inp: InputStream, out: OutputStream): Boolean {
        val a = h["authorization"] ?: ""
        var ok = false
        if (a.startsWith("Basic ")) {
            try { ok = MessageDigest.isEqual(Base64.getDecoder().decode(a.substring(6).trim()), cred) } catch (_: Exception) {}
        }
        if (!ok) {
            send(out, 401, "Login required".toByteArray(), "text/plain", mapOf("WWW-Authenticate" to "Basic realm=\"Phone NAS\""))
            return method == "GET"
        }
        val qi = target.indexOf('?')
        val path = dec(if (qi >= 0) target.substring(0, qi) else target)
        val q = if (qi >= 0) query(target.substring(qi + 1)) else emptyMap()
        if (method == "GET" && path.startsWith("/f/")) return sendFile(out, resolve(path.substring(3)), h)
        if (method == "GET") {
            val rel = if (path.startsWith("/d/")) path.substring(3).trim('/') else ""
            val d = resolve(rel)
            if (d != null && d.isDirectory) listing(out, d, rel) else send(out, 404, "Not found".toByteArray(), "text/plain")
            return true
        }
        if (method == "PUT" && path == "/up") return upload(out, inp, h, q)
        send(out, 405, "Method not allowed".toByteArray(), "text/plain")
        return false
    }

    private fun query(q: String): Map<String, String> =
        q.split("&").filter { it.contains("=") }.associate {
            val i = it.indexOf('=')
            dec(it.substring(0, i)) to dec(it.substring(i + 1))
        }

    // ---------- file download (Range supported, so videos can seek) ----------
    private fun sendFile(out: OutputStream, f: File?, h: Map<String, String>): Boolean {
        if (f == null || !f.isFile) { send(out, 404, "Not found".toByteArray(), "text/plain"); return true }
        val size = f.length()
        var start = 0L
        var end = size - 1
        var code = 200
        val m = Regex("bytes=(\\d*)-(\\d*)").find(h["range"] ?: "")
        if (m != null) {
            val s1 = m.groupValues[1]
            val e1 = m.groupValues[2]
            if (s1.isNotEmpty() || e1.isNotEmpty()) {
                if (s1.isNotEmpty()) {
                    start = s1.toLong()
                    if (e1.isNotEmpty()) end = minOf(e1.toLong(), size - 1)
                } else start = maxOf(0L, size - e1.toLong())
                if (start > end || start >= size) {
                    send(out, 416, ByteArray(0), "text/plain", mapOf("Content-Range" to "bytes */$size"))
                    return true
                }
                code = 206
            }
        }
        val hd = linkedMapOf("Content-Type" to mime(f.name), "Accept-Ranges" to "bytes", "Content-Length" to (end - start + 1).toString())
        if (code == 206) hd["Content-Range"] = "bytes $start-$end/$size"
        hdr(out, code, hd)
        return try {
            RandomAccessFile(f, "r").use { r ->
                r.seek(start)
                var left = end - start + 1
                val buf = ByteArray(65536)
                while (left > 0) {
                    val n = r.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
            }
            true
        } catch (e: IOException) { false }
    }

    // ---------- upload ----------
    private fun upload(out: OutputStream, inp: InputStream, h: Map<String, String>, q: Map<String, String>): Boolean {
        val n = h["content-length"]?.toLongOrNull() ?: 0L
        val d = resolve(q["dir"] ?: "")
        val name = File(q["name"] ?: "").name
        if (d == null || !d.isDirectory || name.isEmpty() || name.startsWith(".")) {
            send(out, 400, "bad request".toByteArray(), "text/plain"); return false
        }
        var dest = File(d, name)
        if (dest.isFile && dest.length() == n) {          // already uploaded -> skip
            drain(inp, n)
            send(out, 200, "skipped".toByteArray(), "text/plain")
            return true
        }
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 1
        while (dest.exists()) { dest = File(d, "${base}_$i$ext"); i++ }
        val tmp = File(d, dest.name + ".part")
        var left = n
        try {
            FileOutputStream(tmp).use { f ->
                val buf = ByteArray(65536)
                while (left > 0) {
                    val r = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (r < 0) break
                    f.write(buf, 0, r)
                    left -= r
                }
            }
        } catch (e: IOException) { tmp.delete(); return false }
        if (left > 0 || !tmp.renameTo(dest)) { tmp.delete(); return false }
        q["mt"]?.toLongOrNull()?.let { dest.setLastModified(it) }
        send(out, 200, "ok".toByteArray(), "text/plain")
        return true
    }

    // ---------- gallery page ----------
    private val IMG = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp")
    private val VID = setOf("mp4", "mov", "m4v", "webm", "mkv", "3gp")

    private fun listing(out: OutputStream, d: File, rel: String) {
        val all = d.listFiles()?.filter { !it.name.startsWith(".") } ?: emptyList()
        val dirs = all.filter { it.isDirectory }.sortedBy { it.name.lowercase() }
        val files = all.filter { it.isFile && !it.name.endsWith(".part") }.sortedByDescending { it.lastModified() }
        fun j(n: String) = if (rel.isEmpty()) n else "$rel/$n"
        val sb = StringBuilder()
        if (rel.isNotEmpty()) sb.append("<p><a href=\"/d/${encPath(rel.substringBeforeLast('/', ""))}\">&#8592; Back</a></p>")
        if (dirs.isNotEmpty()) {
            sb.append("<ul>")
            dirs.forEach { sb.append("<li>&#128193; <a href=\"/d/${encPath(j(it.name))}\">${esc(it.name)}</a></li>") }
            sb.append("</ul>")
        }
        sb.append("<div class=g>")
        for (f in files) {
            val u = "/f/" + encPath(j(f.name))
            val e = esc(f.name)
            val x = f.name.substringAfterLast('.', "").lowercase()
            when {
                x in IMG -> sb.append("<div><a href=\"$u\"><img loading=lazy src=\"$u\"></a><div class=c>$e</div></div>")
                x in VID -> sb.append("<div><video controls playsinline preload=metadata src=\"$u#t=0.1\"></video><div class=c>$e</div></div>")
                else -> sb.append("<div><a href=\"$u\">&#128196; $e</a></div>")
            }
        }
        sb.append("</div>")
        val page = PAGE.replace("%%TXT%%", esc(rel)).replace("%%DIR%%", jstr(rel)).replace("%%BODY%%", sb.toString())
        send(out, 200, page.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8")
    }

    private val PAGE = """<!doctype html><meta charset=utf-8>
<meta name=viewport content="width=device-width,initial-scale=1"><title>Phone NAS</title>
<style>
body{font-family:system-ui,sans-serif;margin:0;padding:12px;background:#111;color:#eee}
a{color:#7cc4ff;text-decoration:none}
.g{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:8px;margin-top:12px}
.g img,.g video{width:100%;height:150px;object-fit:cover;border-radius:6px;background:#222}
.c{font-size:12px;word-break:break-all;opacity:.8}
.b{display:inline-block;padding:10px 16px;background:#2a7;border-radius:8px;color:#fff;margin:6px 0}
li{margin:6px 0}
</style>
<h3>/%%TXT%%</h3>
<label class=b>&#8679; Upload photos / videos
<input type=file multiple accept="image/*,video/*" hidden onchange="up(this)"></label>
<div id=st class=c></div>
%%BODY%%
<script>
const DIR=%%DIR%%;
async function up(inp){
  const s=document.getElementById('st'),fs=[...inp.files];let i=0;
  for(const f of fs){i++;s.textContent='Uploading '+i+'/'+fs.length+': '+f.name;
    try{const r=await fetch('/up?dir='+encodeURIComponent(DIR)+'&name='+encodeURIComponent(f.name)+'&mt='+f.lastModified,{method:'PUT',body:f});
      if(!r.ok)throw 0;}catch(e){s.textContent='Failed: '+f.name;return;}}
  s.textContent='Done';location.reload();
}
</script>"""
}
