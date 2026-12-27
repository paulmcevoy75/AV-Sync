package com.example.avsync

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * A tiny web page served from the phone so a computer on the same Wi-Fi can send an audio file
 * with just a browser: open the address shown in the app, drop the file in, done.
 */
class ReceiveServer(
    private val context: Context,
    private val onReceived: (File) -> Unit,
) : NanoHTTPD(PORT) {

    companion object {
        const val PORT = 8765
        fun receivedDir(context: Context) = File(context.filesDir, "received").apply { mkdirs() }

        /** The phone's Wi-Fi address, e.g. 192.168.1.23, or null if not on a network. */
        fun localIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                // Prefer Wi-Fi (wlan) over mobile data or VPN interfaces.
                .sortedBy { if (it.name.startsWith("wlan")) 0 else if (it.name.startsWith("eth")) 1 else 2 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
        } catch (_: Exception) {
            null
        }

        private fun safeName(name: String) =
            name.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[^A-Za-z0-9 ._()\\-]"), "_").trim().ifEmpty { "audio" }.take(120)
    }

    override fun serve(session: IHTTPSession): Response {
        return try {
            when {
                session.method == Method.GET && session.uri == "/" ->
                    newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", PAGE)
                session.method == Method.POST && session.uri == "/upload" -> {
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    val tmp = files["file"]?.let(::File)
                        ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "No file received.")
                    val original = session.parameters["file"]?.firstOrNull() ?: "audio"
                    val name = safeName(original)
                    if (!AudioFolder.isAudio(name, null)) {
                        return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain",
                            "That doesn't look like an audio file ($name). Send an MP3, WAV, M4A, FLAC, etc.")
                    }
                    val dir = receivedDir(context)
                    var dest = File(dir, name)
                    var n = 2
                    while (dest.exists()) dest = File(dir, name.substringBeforeLast('.') + " ($n)." + name.substringAfterLast('.')).also { n++ }
                    tmp.copyTo(dest)
                    onReceived(dest)
                    newFixedLengthResponse(Response.Status.OK, "text/plain", "Received ${dest.name}. It's now selected in AV Sync on your phone.")
                }
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
            }
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "Upload failed: ${e.message}")
        }
    }
}

private val PAGE = """<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Send audio to AV Sync</title>
<style>
 body{font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;max-width:560px;margin:40px auto;padding:0 16px;color:#1b1b1f;background:#fafafa}
 h1{font-size:22px;margin-bottom:4px} p{color:#555}
 #drop{border:2px dashed #888;border-radius:12px;padding:48px 16px;text-align:center;background:#fff;cursor:pointer;margin-top:20px}
 #drop.over{border-color:#3b5bdb;background:#eef2ff}
 progress{width:100%;height:14px;margin-top:16px;display:none}
 #msg{margin-top:12px;font-weight:600}
</style></head><body>
<h1>Send audio to AV Sync</h1>
<p>Drop your recording here, or click to choose it. The phone must stay on this page's Wi-Fi with AV Sync open.</p>
<div id="drop">Drop audio file here<br><small>or click to choose</small></div>
<input id="pick" type="file" accept="audio/*,.wav,.mp3,.m4a,.flac,.aif,.aiff,.ogg,.opus" hidden>
<progress id="bar" max="100" value="0"></progress>
<div id="msg"></div>
<script>
const drop=document.getElementById('drop'),pick=document.getElementById('pick'),bar=document.getElementById('bar'),msg=document.getElementById('msg');
drop.onclick=()=>pick.click();
pick.onchange=()=>{if(pick.files[0])send(pick.files[0])};
drop.ondragover=e=>{e.preventDefault();drop.classList.add('over')};
drop.ondragleave=()=>drop.classList.remove('over');
drop.ondrop=e=>{e.preventDefault();drop.classList.remove('over');if(e.dataTransfer.files[0])send(e.dataTransfer.files[0])};
function send(f){
 const fd=new FormData();fd.append('file',f,f.name);
 const x=new XMLHttpRequest();x.open('POST','/upload');
 bar.style.display='block';bar.value=0;msg.textContent='Sending '+f.name+'…';
 x.upload.onprogress=e=>{if(e.lengthComputable)bar.value=e.loaded/e.total*100};
 x.onload=()=>{msg.textContent=x.responseText;bar.value=100};
 x.onerror=()=>{msg.textContent='Upload failed. Is the phone still on the same Wi-Fi with AV Sync open?'};
 x.send(fd);
}
</script></body></html>"""
