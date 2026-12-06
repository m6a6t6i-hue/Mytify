package pl.mytify.mytify

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Experimental read-only connector. Not registered as a source until playback works. */
internal class JellyfinClient(address:String,token:String,private val user:String,device:String):OriginalAudioSource{
    companion object{
        private const val PAGE=200
        private const val MAX_JSON=8*1024*1024
        private val idPattern=Regex("[A-Za-z0-9_-]{1,128}")
        internal fun validId(s:String)=idPattern.matches(s)
        internal fun authenticate(address:String,username:String,password:String,device:String):Pair<String,String>{
            require(username.trim().isNotEmpty()&&username.length<=512&&password.length<=4096&&validId(device)){"Invalid Jellyfin login"}
            val u=JellyfinSettings.url(address)
            val url=u.newBuilder().addPathSegment("Users").addPathSegment("AuthenticateByName").build()
            val auth="MediaBrowser Client=\"Mytify\", Device=\"Android\", DeviceId=\"$device\", Version=\"0.30\""
            val client=OkHttpClient.Builder().connectTimeout(8,TimeUnit.SECONDS).callTimeout(25,TimeUnit.SECONDS)
                .followRedirects(false).followSslRedirects(false).build()
            val body=obj("Username" to username,"Pw" to password).toString().toRequestBody("application/json".toMediaType())
            val request=Request.Builder().url(url).header("Authorization",auth).header("Accept","application/json").post(body).build()
            val response=try{client.newCall(request).execute()}catch(_:java.io.IOException){error("Jellyfin connection failed")}
            val v=response.use{r->
                require(r.isSuccessful){"Jellyfin login failed (HTTP "+r.code+")"}
                val input=r.body?.byteStream()?:error("Empty Jellyfin login response")
                val out=java.io.ByteArrayOutputStream()
                val buffer=ByteArray(8192)
                while(true){
                    val n=input.read(buffer)
                    if(n<0)break
                    check(n>0&&out.size()+n<=1024*1024){"Invalid Jellyfin login response"}
                    out.write(buffer,0,n)
                }
                JSONObject(String(out.toByteArray(),Charsets.UTF_8))
            }
            val user=v.optJSONObject("User")?.optString("Id").orEmpty()
            val token=v.optString("AccessToken")
            require(validId(user)&&validId(token)){"Invalid Jellyfin login response"}
            return user to token
        }
        internal fun parse(v:JSONObject):Song?{
            val id=v.optString("Id")
            if(!validId(id)||v.optString("Type")!="Audio")return null
            val sources=v.optJSONArray("MediaSources")
            val source=if(sources?.length()==1)sources.optJSONObject(0) else null
            val streams=source?.optJSONArray("MediaStreams")
            val stream=(0 until (streams?.length()?:0)).mapNotNull{streams?.optJSONObject(it)}.firstOrNull{it.optString("Type")=="Audio"}
            val codec=stream?.optString("Codec")?.lowercase().orEmpty()
            val container=source?.optString("Container")?.lowercase().orEmpty()
            val format=when(codec){
                "flac"->"FLAC";"alac"->"ALAC";"mp3"->"MP3";"aac"->"AAC";"opus"->"OPUS";"vorbis"->"OGG"
                else->when{
                    codec.startsWith("pcm_")&&container=="wav"->"WAV"
                    codec.startsWith("pcm_")&&container in listOf("aif","aiff")->"AIFF"
                    else->"AUDIO"
                }
            }
            fun names(key:String):String{
                val list=v.optJSONArray(key)?:return ""
                return (0 until minOf(16,list.length())).mapNotNull{list.opt(it) as? String}.joinToString(", ").take(2048)
            }
            val albumId=v.optString("AlbumId")
            val art=when{
                !v.optJSONObject("ImageTags")?.optString("Primary").isNullOrEmpty()->id
                validId(albumId)&&v.optString("AlbumPrimaryImageTag").isNotEmpty()->albumId
                else->null
            }
            return Song(id,v.optString("Name").take(2048),v.optString("Album").take(2048),names("Artists"),
                names("AlbumArtists").ifEmpty{v.optString("AlbumArtist").take(2048)},
                v.optLong("RunTimeTicks").coerceAtLeast(0)/10000,
                v.optInt("IndexNumber").coerceIn(0,9999),v.optInt("ParentIndexNumber").coerceIn(0,9999),
                v.optInt("ProductionYear").takeIf{it in 1000..9999}?:0,
                source?.optLong("Size")?.coerceAtLeast(0)?:0,format,
                stream?.optInt("SampleRate")?.takeIf{it in 1..768000}?:0,
                if(format in setOf("FLAC","ALAC","WAV","AIFF"))stream?.optInt("BitDepth")?.takeIf{it in 1..64}?:0 else 0,
                v.optJSONObject("UserData")?.optBoolean("IsFavorite")?:false,v.optJSONObject("UserData")?.opt("IsFavorite") is Boolean,art)
        }
    }
    data class Song(val id:String,val title:String,val album:String,val artist:String,val albumArtist:String,
        val durationMs:Long,val track:Int,val disc:Int,val year:Int,val size:Long,val format:String,
        val sampleRate:Int,val bitDepth:Int,val favorite:Boolean,val favoriteKnown:Boolean,val artwork:String?)
    data class Page(val tracks:List<Song>,val rawCount:Int,val total:Int)
    private val base:HttpUrl
    private val auth:String
    private val client=OkHttpClient.Builder().connectTimeout(8,TimeUnit.SECONDS).callTimeout(25,TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    init{
        val u=JellyfinSettings.url(address)
        require(validId(token)&&validId(user)&&validId(device)){"Invalid Jellyfin credentials"}
        base=u
        auth="MediaBrowser Client=\"Mytify\", Device=\"Android\", DeviceId=\"$device\", Version=\"0.30\", Token=\"$token\""
    }
    private fun endpoint(vararg parts:String):HttpUrl.Builder{
        val b=base.newBuilder().encodedPath("/")
        base.pathSegments.filter{it.isNotEmpty()}.forEach{b.addPathSegment(it)}
        parts.forEach{b.addPathSegment(it)}
        return b
    }
    private fun get(url:HttpUrl,accept:String,range:String?=null):Response{
        val b=Request.Builder().url(url).header("Authorization",auth).header("Accept",accept).header("Accept-Encoding","identity")
        if(range!=null)b.header("Range",range)
        val r=try{client.newCall(b.build()).execute()}catch(_:java.io.IOException){error("Jellyfin connection failed")}
        if(!r.isSuccessful){val code=r.code;r.close();error("Jellyfin HTTP $code")}
        return r
    }
    private fun bytes(response:Response,limit:Int):ByteArray=response.use{r->
        val stream=r.body?.byteStream()?:error("Empty Jellyfin response")
        val out=java.io.ByteArrayOutputStream()
        val buffer=ByteArray(16384)
        while(true){
            val n=stream.read(buffer,0,minOf(buffer.size,limit+1-out.size()))
            if(n<0)break
            if(n==0)error("Jellyfin response stalled")
            out.write(buffer,0,n)
            check(out.size()<=limit){"Jellyfin response too large"}
        }
        out.toByteArray()
    }
    fun logout(){
        val request=Request.Builder().url(endpoint("Sessions","Logout").build()).header("Authorization",auth)
            .post(ByteArray(0).toRequestBody(null)).build()
        client.newCall(request).execute().use{require(it.isSuccessful){"Jellyfin logout failed"}}
    }
    fun favorite(id:String,liked:Boolean){
        require(validId(id))
        val url=endpoint("UserFavoriteItems",id).addQueryParameter("userId",user).build()
        val builder=Request.Builder().url(url).header("Authorization",auth)
        if(liked)builder.post(ByteArray(0).toRequestBody(null))else builder.delete()
        val response=try{client.newCall(builder.build()).execute()}catch(_:java.io.IOException){error("Jellyfin favorite sync connection failed")}
        response.use{require(it.isSuccessful){"Jellyfin favorite sync HTTP "+it.code}}
    }
    fun ping(){
        val v=JSONObject(String(bytes(get(endpoint("Users","Me").build(),"application/json"),1024*1024),Charsets.UTF_8))
        require(v.optString("Id").replace("-","").equals(user.replace("-",""),true)){"Jellyfin user does not match"}
    }
    fun page(offset:Int):Page{
        require(offset in 0..1000000)
        val url=endpoint("Items").addQueryParameter("UserId",user).addQueryParameter("Recursive","true")
            .addQueryParameter("IncludeItemTypes","Audio").addQueryParameter("Fields","MediaSources,MediaStreams")
            .addQueryParameter("SortBy","AlbumArtist,Album,SortName").addQueryParameter("EnableTotalRecordCount","true").addQueryParameter("EnableUserData","true").addQueryParameter("SortOrder","Ascending")
            .addQueryParameter("StartIndex",offset.toString()).addQueryParameter("Limit",PAGE.toString()).build()
        val v=JSONObject(String(bytes(get(url,"application/json"),MAX_JSON),Charsets.UTF_8))
        val items=v.getJSONArray("Items")
        val total=v.getInt("TotalRecordCount")
        require(items.length()<=PAGE&&total in 0..1000000&&v.getInt("StartIndex")==offset){"Invalid Jellyfin page"}
        return Page((0 until items.length()).mapNotNull{items.optJSONObject(it)?.let(::parse)},items.length(),total)
    }
    data class PlaylistSnapshot(val id:String,val name:String,val items:List<String>)
    private fun playlistPages(parts:List<String>,limit:Int,listing:Boolean):List<JSONObject>{
        val rows=mutableListOf<JSONObject>()
        var total:Int?=null
        while(true){
            val u=endpoint(*parts.toTypedArray()).addQueryParameter("userId",user)
                .addQueryParameter("startIndex",rows.size.toString()).addQueryParameter("limit",PAGE.toString())
                .addQueryParameter("enableImages","false").addQueryParameter("enableUserData","false")
            if(listing)u.addQueryParameter("Recursive","true").addQueryParameter("IncludeItemTypes","Playlist")
                .addQueryParameter("EnableTotalRecordCount","true").addQueryParameter("SortBy","SortName")
            val v=JSONObject(String(bytes(get(u.build(),"application/json"),MAX_JSON),Charsets.UTF_8))
            val n=v.getInt("TotalRecordCount")
            val page=v.getJSONArray("Items")
            require(n in 0..limit&&(total==null||total==n)&&v.getInt("StartIndex")==rows.size&&page.length()<=PAGE&&rows.size+page.length()<=n){"Incomplete Jellyfin playlist page"}
            total=n
            require(page.length()>0||rows.size==n){"Premature Jellyfin playlist page end"}
            for(i in 0 until page.length())rows.add(page.getJSONObject(i))
            if(rows.size==n)return rows
        }
    }
    fun createPlaylist(name:String,items:List<String>):String{
        require(name.isNotBlank()&&name.length<=100&&items.isNotEmpty()&&items.size<=10000&&items.all{validId(it)}){"Invalid Jellyfin playlist"}
        val body=obj("Name" to name,"Ids" to org.json.JSONArray(items),"UserId" to user,"MediaType" to "Audio","IsPublic" to false)
            .toString().toRequestBody("application/json".toMediaType())
        val request=Request.Builder().url(endpoint("Playlists").build()).header("Authorization",auth)
            .header("Accept","application/json").post(body).build()
        val response=try{client.newCall(request).execute()}catch(_:java.io.IOException){error("Jellyfin playlist creation unconfirmed; refresh before retrying")}
        if(!response.isSuccessful){val code=response.code;response.close();error("Jellyfin playlist creation HTTP "+code+"; refresh before retrying")}
        val id=JSONObject(String(bytes(response,1024*1024),Charsets.UTF_8)).optString("Id")
        require(validId(id)){"Jellyfin playlist ID missing; refresh before retrying"}
        return id
    }
    fun playlists():List<PlaylistSnapshot>{
        val out=mutableListOf<PlaylistSnapshot>()
        val seen=HashSet<String>()
        var budget=100000
        for(v in playlistPages(listOf("Items"),1000,true)){
            val id=v.optString("Id")
            require(validId(id)&&v.optString("Type")=="Playlist"&&seen.add(id)){"Invalid or duplicate Jellyfin playlist"}
            val type=v.optString("MediaType")
            if(type=="Video"||type=="Photo")continue
            val items=playlistPages(listOf("Playlists",id,"Items"),minOf(10000,budget),false)
            budget-=items.size
            if(items.any{it.optString("Type")!="Audio"}||items.isEmpty()&&type!="Audio")continue
            val ids=items.map{it.optString("Id").also{item->require(validId(item))}}
            out.add(PlaylistSnapshot(id,v.optString("Name").take(2048),ids))
        }
        return out
    }
    fun artwork(id:String):ByteArray{
        require(validId(id))
        val url=endpoint("Items",id,"Images","Primary").addQueryParameter("maxWidth","600").addQueryParameter("maxHeight","600").build()
        val r=get(url,"image/*")
        if(r.header("Content-Type")?.startsWith("image/")!=true){r.close();error("Invalid Jellyfin artwork")}
        return bytes(r,4*1024*1024)
    }
    private fun range(id:String,from:Long,to:Long):Response{
        require(validId(id)&&from>=0&&to>=from&&to-from<8*1024*1024)
        val url=endpoint("Audio",id,"stream").addQueryParameter("static","true").addQueryParameter("UserId",user).build()
        val r=get(url,"audio/*, application/octet-stream","bytes=$from-$to")
        if(r.code!=206){r.close();error("Jellyfin original byte ranges unavailable")}
        return r
    }

    /** Probe the actual static file size. Do not rely on catalog metadata alone. */
    override fun size(id:String,expected:Long):Long{
        val block=readBytes(id,0,1,null)
        require(expected==0L||expected==block.total){"Jellyfin file size changed"}
        return block.total
    }
    /** Bounded sequential reader shared by downloads and local network relay.
     * Each block is independently checked against the initial size probe.
     */
    fun input(id:String,total:Long,offset:Long=0):java.io.InputStream{
        require(total>0&&offset in 0..total)
        return object:java.io.InputStream(){
            private var position=offset
            private var block=ByteArray(0)
            private var blockStart=offset
            private var closed=false
            override fun read():Int{
                val b=ByteArray(1)
                return if(read(b,0,1)<0)-1 else b[0].toInt() and 255
            }
            override fun read(b:ByteArray,off:Int,len:Int):Int{
                if(off<0||len<0||off>b.size-len)throw IndexOutOfBoundsException()
                if(closed)throw java.io.IOException("Jellyfin stream closed")
                if(len==0)return 0
                if(position==total)return -1
                if(position-blockStart>=block.size){
                    val want=minOf(524288L,total-position).toInt()
                    block=try{readBytes(id,position,want,total).bytes}catch(e:Exception){
                        throw java.io.IOException("Jellyfin audio read failed",e)
                    }
                    blockStart=position
                }
                val at=(position-blockStart).toInt()
                val n=minOf(len,block.size-at)
                System.arraycopy(block,at,b,off,n)
                position+=n
                return n
            }
            override fun close(){closed=true;block=ByteArray(0)}
        }
    }
    override fun readBytes(id:String,start:Long,length:Int,expected:Long?):OriginalAudioBlock{
        require(start>=0&&length in 1..524288&&start<=Long.MAX_VALUE-length)
        val end=start+length-1
        val response=range(id,start,end)
        response.use{r->
            val total=JellyfinRanges.validate(r.header("Content-Range"),start,end,expected)
            require(r.header("Content-Encoding").let{it==null||it.equals("identity",true)}){"Encoded Jellyfin audio response"}
            val kind=r.header("Content-Type").orEmpty().lowercase()
            require(!kind.contains("json")&&!kind.contains("xml")&&!kind.contains("html")&&!kind.startsWith("text/")){"Jellyfin returned non-audio"}
            val declared=r.header("Content-Length")
            require(declared==null||declared.toLongOrNull()==length.toLong()){"Wrong Jellyfin Content-Length"}
            val data=bytes(r,length)
            require(data.size==length){"Truncated Jellyfin audio response"}
            return OriginalAudioBlock(data,total)
        }
    }
}

internal object JellyfinRanges{
    private val pattern=Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
    fun validate(header:String?,start:Long,end:Long,expected:Long?):Long{
        val match=header?.let{pattern.matchEntire(it)}?:error("Invalid Jellyfin Content-Range")
        val first=match.groupValues[1].toLongOrNull()
        val last=match.groupValues[2].toLongOrNull()
        val total=match.groupValues[3].toLongOrNull()?:error("Unknown Jellyfin size")
        require(first==start&&last==end&&start>=0&&start<=end&&end<total&&(expected==null||expected==total)){"Unexpected Jellyfin byte range or size"}
        return total
    }
}


internal data class JellyfinSettings(val name:String,val url:String,val user:String,val device:String=""){
    fun json()=obj("protocol" to "jellyfin","name" to name,"url" to url,"user" to user,"domain" to device)
    companion object{
        /** Addresses that stay in the home network (or Tailscale): no TLS needed there, as with Navidrome. */
        fun homeHost(host:String):Boolean{
            val name=host.trimEnd('.').lowercase()
            if(name.contains(':'))return name=="::1"||name.startsWith("fc")||name.startsWith("fd")||Regex("fe[89ab].*").matches(name)
            val o=name.split('.').map{it.toIntOrNull()}
            if(o.size==4&&o.all{it!=null&&it in 0..255}){
                val a=o[0]!!;val b=o[1]!!
                return a==10||a==127||a==192&&b==168||a==172&&b in 16..31||a==169&&b==254||a==100&&b in 64..127
            }
            return name.isNotEmpty()&&(!name.contains('.')||listOf(".local",".lan",".home",".home.arpa",".internal").any{name.endsWith(it)})
        }
        fun url(address:String):HttpUrl{
            val typed=address.trim()
            // Typed without a scheme: a home server normally has no certificate.
            val full=if(typed.contains("://"))typed else (if("http://$typed".toHttpUrlOrNull()?.let{homeHost(it.host)}==true)"http://" else "https://")+typed
            val u=full.toHttpUrlOrNull()
            require(u!=null&&u.username.isEmpty()&&u.password.isEmpty()&&u.query==null&&u.fragment==null){"Adres serwera jest nieprawidłowy."}
            require(u.isHttps||homeHost(u.host)){"Jellyfin poza siecią domową wymaga adresu https://."}
            return u
        }
        fun cleanAddress(address:String):String{
            val u=url(address)
            return u.newBuilder().encodedPath(u.encodedPath.trimEnd('/')+"/").build().toString()
        }
        fun parse(j:JSONObject):JellyfinSettings{
            val root=cleanAddress(j.optString("url"))
            val user=j.optString("user").trim()
            require(JellyfinClient.validId(user)){"Invalid Jellyfin user ID"}
            val device=j.optString("domain").takeIf{JellyfinClient.validId(it)}.orEmpty()
            return JellyfinSettings(j.optString("name").trim().take(80).ifEmpty{"Jellyfin"},root,user,device)
        }
    }
    fun client(token:String,id:String)=JellyfinClient(url,token,user,device.ifEmpty{sha(("mytify-jellyfin-android\u0000"+id).toByteArray())})
}


// No password leaves this native preparation path as persisted settings.
internal class JellyfinPrepared(val settings:JellyfinSettings,val token:String,val fresh:Boolean){
    fun client(id:String)=settings.client(token,id)
}
internal fun prepareJellyfin(context:android.content.Context,catalog:Catalog,id:String?,config:JSONObject):JellyfinPrepared{
    val address=JellyfinSettings.cleanAddress(config.optString("url"))
    val old=id?.let{
        val j=catalog.sourceSettings(it)?:error("Missing Jellyfin settings")
        require(j.optString("protocol")=="jellyfin")
        JellyfinSettings.parse(j).also{v->require(v.url==address){"Add a new Jellyfin source for a different server"}}
    }
    val has=config.has("password")&&!config.isNull("password")
    if(config.optString("authMode")!="password"){
        val settings=JellyfinSettings.parse(config)
        val token=if(has)config.getString("password") else id?.let{Secrets.load(context,it)}?:error("Missing Jellyfin token")
        return JellyfinPrepared(settings,token,false)
    }
    val name=config.optString("name").trim().take(80).ifEmpty{"Jellyfin"}
    val username=config.optString("user").trim()
    if(username.isEmpty()&&!has){
        val saved=old?:error("Enter Jellyfin username and password")
        return JellyfinPrepared(saved.copy(name=name),Secrets.load(context,id!!)?:error("Missing Jellyfin token"),false)
    }
    require(has&&username.isNotEmpty()){"Enter Jellyfin username and password"}
    val device=java.util.UUID.randomUUID().toString()
    val (user,token)=JellyfinClient.authenticate(address,username,config.getString("password"),device)
    if(old!=null&&!old.user.replace("-","").equals(user.replace("-",""),true)){
        runCatching{JellyfinClient(address,token,user,device).logout()}
        error("Add a new Jellyfin source for a different account")
    }
    return JellyfinPrepared(JellyfinSettings(name,address,old?.user?:user,device),token,true)
}

// Serialize favorite pushes with Jellyfin catalog reads across Catalog instances.
internal object JellyfinSyncLock
