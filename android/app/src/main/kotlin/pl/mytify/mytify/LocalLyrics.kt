package pl.mytify.mytify

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as DC
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Bounded local-only read. No provider permission escalation, no media file writes. */
internal object LocalLyrics {
    private const val LIMIT=262144
    private const val TAG_LIMIT=16*1024*1024
    internal fun text(bytes:ByteArray):String?=runCatching {
        val charset=when{
            bytes.size>=2 && ((bytes[0].toInt() and 255)==255 && (bytes[1].toInt() and 255)==254 ||
                (bytes[0].toInt() and 255)==254 && (bytes[1].toInt() and 255)==255)->Charsets.UTF_16
            else->Charsets.UTF_8
        }
        charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF").takeIf{it.isNotBlank() && '\u0000' !in it}
    }.getOrNull()
    fun read(context:Context,uri:Uri):JSONObject?{
        val resolver=context.contentResolver
        val siblings=mutableMapOf<String,Uri>()
        if(uri.scheme=="file"){
            val audio=File(uri.path ?: return null)
            for(ext in listOf("ttml","lrc","txt")){
                val file=File(audio.parentFile,audio.nameWithoutExtension+"."+ext)
                if(file.isFile && file.canonicalFile==file.absoluteFile)siblings[ext]=Uri.fromFile(file)
            }
        }else if(uri.scheme=="content" && uri.authority=="com.android.externalstorage.documents" && DC.isTreeUri(uri)){
            // Only ExternalStorageProvider has path-shaped document IDs.
            // Retain original granted tree; never synthesize a permission to a different root.
            val id=DC.getDocumentId(uri)
            val root=DC.getTreeDocumentId(uri)
            val parent=id.substringBeforeLast('/',id.substringBefore(':')+":")
            val name=id.substringAfterLast('/').substringAfterLast(':').substringBeforeLast('.')
            if(parent==root || parent.startsWith(root.trimEnd('/')+"/") || root.endsWith(":") && parent.startsWith(root)){
                resolver.query(DC.buildChildDocumentsUriUsingTree(uri,parent),
                    arrayOf(DC.Document.COLUMN_DOCUMENT_ID,DC.Document.COLUMN_DISPLAY_NAME),null,null,null)?.use{c->
                    var seen=0
                    while(c.moveToNext() && seen++<10000){
                        val child=c.getString(0);val label=c.getString(1)
                        for(ext in listOf("ttml","lrc","txt")){
                            if(label==name+"."+ext && child.startsWith(parent.trimEnd('/')+(if(parent.endsWith(":"))"" else "/"))){
                                siblings[ext]=DC.buildDocumentUriUsingTree(uri,child)
                            }
                        }
                    }
                }
            }
        }
        for(ext in listOf("ttml","lrc","txt")){
            val side=siblings[ext] ?: continue
            val s=runCatching { resolver.openInputStream(side)?.use { text(readLimited(it,LIMIT)) } }.getOrNull()
            if(s!=null)return obj("text" to s,"source" to ext)
        }
        val embedded=resolver.openInputStream(uri)?.buffered()?.use { embedded(it) }
        return embedded?.let { obj("text" to it,"source" to "embedded") }
    }
    /** Read only matching sidecars below an already configured share root. */
    fun readSmb(share:com.hierynomus.smbj.share.DiskShare,audio:String):JSONObject?{
        val stem=audio.substringBeforeLast('.')
        for(ext in listOf("ttml","lrc","txt")){
            val path=stem+"."+ext
            if(!share.fileExists(path.replace('/','\\')))continue
            val bytes=Smb.openFile(share,path).use{file->
                val out=java.io.ByteArrayOutputStream()
                val buffer=ByteArray(16384)
                var at=0L
                while(at<=LIMIT){
                    val n=file.read(buffer,at,0,minOf(buffer.size,LIMIT+1-at.toInt()))
                    if(n<=0)break
                    out.write(buffer,0,n);at+=n
                }
                out.toByteArray().takeIf{it.size<=LIMIT}
            } ?: continue
            val s=text(bytes) ?: continue
            return obj("text" to s,"source" to ext)
        }
        return null
    }
    private fun InputStream.exact(n:Int):ByteArray?{
        val b=ByteArray(n);var at=0
        while(at<n){val k=read(b,at,n-at);if(k<=0)return null;at+=k}
        return b
    }
    private fun InputStream.skipAll(n:Int):Boolean{
        var left=n.toLong()
        while(left>0){val k=skip(left);if(k>0)left-=k else if(read()<0)return false else left--}
        return true
    }
    private fun u(b:Byte)=b.toInt() and 255
    private fun sync(b:ByteArray,at:Int):Int?{
        var n=0
        for(i in at until at+4){val v=u(b[i]);if(v>127)return null;n=(n shl 7) or v}
        return n
    }
    /** FLAC Vorbis comments and common uncompressed ID3v2.3/2.4 USLT.
     * Unsupported compressed/unsynchronized tags are ignored, never guessed.
     */
    internal fun embedded(input:InputStream):String?{
        val stream=if(input.markSupported())input else input.buffered()
        stream.mark(10)
        val head=stream.exact(4) ?: return null
        stream.reset()
        return when{
            String(head,Charsets.US_ASCII)=="fLaC"->flac(stream)
            String(head,0,3,Charsets.US_ASCII)=="ID3"->id3(stream)
            else->null
        }
    }
    private fun flac(input:InputStream):String?{
        input.exact(4) ?: return null
        var total=0
        repeat(128){
            val h=input.exact(4) ?: return null
            val type=u(h[0]) and 127
            val size=(u(h[1]) shl 16) or (u(h[2]) shl 8) or u(h[3])
            total+=size
            if(total>TAG_LIMIT)return null
            if(type==4 && size<=LIMIT){
                val data=input.exact(size) ?: return null
                val b=ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                if(b.remaining()<4)return null
                val vendor=b.int
                if(vendor<0 || vendor>b.remaining()-4)return null
                b.position(b.position()+vendor)
                val count=b.int
                if(count !in 0..10000)return null
                repeat(count){
                    if(b.remaining()<4)return null
                    val len=b.int
                    if(len<0 || len>b.remaining())return null
                    val bytes=ByteArray(len);b.get(bytes)
                    val value=text(bytes) ?: return@repeat
                    val key=value.substringBefore('=').uppercase(java.util.Locale.ROOT)
                    if(key in listOf("LYRICS","UNSYNCEDLYRICS","UNSYNCED LYRICS")){
                        return value.substringAfter('=',"").takeIf{it.isNotBlank()}
                    }
                }
            }else if(!input.skipAll(size))return null
            if(u(h[0]) and 128 !=0)return null
        }
        return null
    }
    private fun id3(input:InputStream):String?{
        val h=input.exact(10) ?: return null
        val version=u(h[3]);if(version !in 3..4 || u(h[5])!=0)return null
        var remain=sync(h,6) ?: return null
        if(remain>TAG_LIMIT)return null
        while(remain>=10){
            val frame=input.exact(10) ?: return null;remain-=10
            if(frame[0].toInt()==0)return null
            val id=String(frame,0,4,Charsets.US_ASCII)
            val len=if(version==4)sync(frame,4) ?: return null else ByteBuffer.wrap(frame,4,4).int
            if(len<0 || len>remain)return null
            remain-=len
            if(id=="USLT" && len in 5..LIMIT && frame[8].toInt()==0 && frame[9].toInt()==0){
                val body=input.exact(len) ?: return null
                val enc=u(body[0]);val step=if(enc==1 || enc==2)2 else 1
                val charset=when(enc){0->Charsets.ISO_8859_1;1->Charsets.UTF_16;2->Charsets.UTF_16BE;3->Charsets.UTF_8;else->return null}
                var at=4
                while(at+step<=len){
                    if(body[at].toInt()==0 && (step==1 || body[at+1].toInt()==0)){
                        at+=step
                        return String(body,at,len-at,charset).trim('\u0000','\uFEFF').takeIf{it.isNotBlank()}
                    }
                    at+=step
                }
            }else if(!input.skipAll(len))return null
        }
        return null
    }
}
