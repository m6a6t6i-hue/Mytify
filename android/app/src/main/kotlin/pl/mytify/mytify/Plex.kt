package pl.mytify.mytify

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Experimental Plex PMS client. Only same-origin requests, token header, no redirects. */
internal class PlexClient(address:String,private val token:String,private val device:String):OriginalAudioSource{
    companion object{
        private const val PAGE=200
        private val numeric=Regex("[0-9]{1,20}")
        private val opaque=Regex("[A-Za-z0-9_.-]{1,128}")
        internal fun partKey(s:String):Boolean{
            val p=s.split('/')
            return p.size==6&&p[0].isEmpty()&&p[1]=="library"&&p[2]=="parts"&&numeric.matches(p[3])&&numeric.matches(p[4])&&opaque.matches(p[5])&&p[5]!="."&&p[5]!=".."
        }
        internal fun artKey(s:String):Boolean{
            val p=s.split('/')
            return p.size in 5..6&&p[0].isEmpty()&&p[1]=="library"&&p[2]=="metadata"&&numeric.matches(p[3])&&p[4]=="thumb"&&(p.size==5||numeric.matches(p[5]))
        }
        internal fun parse(v:JSONObject):Song?{
            val id=v.optString("ratingKey")
            if(!numeric.matches(id)||v.optString("type")!="track")return null
            val media=v.optJSONArray("Media")?.takeIf{it.length()==1}?.optJSONObject(0)?:return null
            val part=media.optJSONArray("Part")?.takeIf{it.length()==1}?.optJSONObject(0)?:return null
            val key=part.optString("key")
            if(!partKey(key))return null
            val codec=media.optString("audioCodec").lowercase()
            val container=media.optString("container").lowercase()
            val format=when(codec){
                "flac"->"FLAC";"alac"->"ALAC";"mp3"->"MP3";"aac"->"AAC";"opus"->"OPUS";"vorbis"->"OGG"
                else->when{
                    codec.startsWith("pcm_")&&container=="wav"->"WAV"
                    codec.startsWith("pcm_")&&container in listOf("aif","aiff")->"AIFF"
                    else->"AUDIO"
                }
            }
            val streams=part.optJSONArray("Stream")
            val stream=(0 until (streams?.length()?:0)).mapNotNull{streams?.optJSONObject(it)}.filter{it.optInt("streamType")==2}.singleOrNull()
            val art=v.optString("parentThumb").takeIf{artKey(it)}?:v.optString("thumb").takeIf{artKey(it)}
            val albumArtist=v.optString("grandparentTitle").take(2048)
            return Song(id,v.optString("title").take(2048),v.optString("parentTitle").take(2048),
                v.optString("originalTitle").take(2048).ifEmpty{albumArtist},albumArtist,v.optLong("duration").coerceAtLeast(0),
                v.optInt("index").coerceIn(0,9999),v.optInt("parentIndex").coerceIn(0,9999),v.optInt("year").takeIf{it in 1000..9999}?:0,
                part.optLong("size").coerceAtLeast(0),format,stream?.optInt("samplingRate")?.takeIf{it in 1..768000}?:0,
                if(format in setOf("FLAC","ALAC","WAV","AIFF"))stream?.optInt("bitDepth")?.takeIf{it in 1..64}?:0 else 0,key,art,
                v.optDouble("userRating",Double.NaN).takeIf{it in 0.0..10.0},
                v.optLong("viewCount",-1).takeIf{it>=0},v.optLong("lastViewedAt",-1).takeIf{it>=0})
        }
    }
    data class Section(val id:String,val name:String)
    data class Song(val id:String,val title:String,val album:String,val artist:String,val albumArtist:String,
        val durationMs:Long,val track:Int,val disc:Int,val year:Int,val size:Long,val format:String,
        val sampleRate:Int,val bitDepth:Int,val part:String,val artwork:String?,
        val userRating:Double?=null,val viewCount:Long?=null,val lastViewedAt:Long?=null)
    data class Page(val tracks:List<Song>,val rawCount:Int,val total:Int)
    private val base:HttpUrl
    private val client=OkHttpClient.Builder().connectTimeout(8,TimeUnit.SECONDS).callTimeout(25,TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    init{
        val u=address.trim().toHttpUrlOrNull()?:error("Invalid Plex address")
        require(u.scheme=="https"&&u.username.isEmpty()&&u.password.isEmpty()&&u.query==null&&u.fragment==null&&u.encodedPath=="/"){"Plex requires an HTTPS server origin"}
        require(Regex("[A-Za-z0-9_.-]{1,8192}").matches(token)&&opaque.matches(device)){"Invalid Plex credentials"}
        base=u
    }
    private fun url(path:String)=base.newBuilder().encodedPath(path)
    private fun get(url:HttpUrl,accept:String,range:String?=null):Response{
        val b=Request.Builder().url(url).header("X-Plex-Token",token).header("X-Plex-Client-Identifier",device)
            .header("X-Plex-Product","Mytify").header("X-Plex-Platform","Android").header("Accept",accept).header("Accept-Encoding","identity")
        if(range!=null)b.header("Range",range)
        val r=try{client.newCall(b.build()).execute()}catch(_:java.io.IOException){error("Plex connection failed")}
        if(!r.isSuccessful){val code=r.code;r.close();error("Plex HTTP "+code)}
        return r
    }
    private fun bytes(response:Response,max:Int):ByteArray=response.use{r->
        val input=r.body?.byteStream()?:error("Empty Plex response")
        val out=java.io.ByteArrayOutputStream()
        val buffer=ByteArray(16384)
        while(true){
            val n=input.read(buffer,0,minOf(buffer.size,max+1-out.size()))
            if(n<0)break
            check(n>0&&out.size()+n<=max){"Invalid or oversized Plex response"}
            out.write(buffer,0,n)
        }
        out.toByteArray()
    }
    private fun json(url:HttpUrl)=JSONObject(String(bytes(get(url,"application/json"),8*1024*1024),Charsets.UTF_8)).getJSONObject("MediaContainer")
    fun identity():String{
        val value=json(url("/identity").build()).optString("machineIdentifier")
        require(opaque.matches(value)){"Invalid Plex server identity"}
        return value
    }
    fun track(id:String):Song{
        require(numeric.matches(id)){"Invalid Plex track ID"}
        val rows=json(url("/library/metadata/"+id).build()).getJSONArray("Metadata")
        require(rows.length()==1){"Missing Plex track"}
        val song=parse(rows.getJSONObject(0))?:error("Unsupported Plex track version")
        require(song.id==id){"Unexpected Plex track ID"}
        return song
    }
    private fun putAction(path:String,id:String,rating:String?=null){
        require(numeric.matches(id))
        val address=url(path).addQueryParameter("identifier","com.plexapp.plugins.library").addQueryParameter("key",id)
        if(rating!=null)address.addQueryParameter("rating",rating)
        val request=Request.Builder().url(address.build()).header("X-Plex-Token",token).header("X-Plex-Client-Identifier",device)
            .header("X-Plex-Product","Mytify").header("X-Plex-Platform","Android")
            .put(okhttp3.FormBody.Builder().build()).build()
        val r=try{client.newCall(request).execute()}catch(_:java.io.IOException){error("Plex write unconfirmed")}
        r.use{require(it.isSuccessful){"Plex write HTTP "+it.code}}
    }
    fun favorite(id:String,liked:Boolean):Double?{
        val current=track(id).userRating
        if(current!=null&&current>0&&current<10)return null
        val wanted=if(liked)10.0 else 0.0
        if(current==wanted||(!liked&&current==null))return wanted
        putAction("/:/rate",id,if(liked)"10" else "0")
        return wanted
    }
    fun scrobble(id:String)=putAction("/:/scrobble",id)
    fun sections():List<Section>{
        val v=json(url("/library/sections").build())
        val rows=v.optJSONArray("Directory")?:org.json.JSONArray()
        require(rows.length()<=1000&&v.getInt("size")==rows.length()){"Incomplete Plex sections"}
        val seen=HashSet<String>()
        return (0 until rows.length()).mapNotNull{i->
            val row=rows.getJSONObject(i)
            if(row.optString("type")!="artist")null else{
                val id=row.optString("key")
                require(numeric.matches(id)&&seen.add(id)){"Invalid Plex section"}
                Section(id,row.optString("title").take(2048))
            }
        }
    }
    fun page(section:String,offset:Int):Page{
        require(numeric.matches(section)&&offset in 0..1000000)
        val v=json(url("/library/sections/"+section+"/all").addQueryParameter("type","10")
            .addQueryParameter("X-Plex-Container-Start",offset.toString()).addQueryParameter("X-Plex-Container-Size",PAGE.toString()).build())
        val rows=v.optJSONArray("Metadata")?:org.json.JSONArray()
        val total=v.getInt("totalSize")
        require(total in 0..1000000&&rows.length()<=PAGE&&v.optInt("offset",0)==offset&&v.getInt("size")==rows.length()&&offset+rows.length()<=total){"Incomplete Plex track page"}
        return Page((0 until rows.length()).mapNotNull{parse(rows.getJSONObject(it))},rows.length(),total)
    }
    private fun playlistRows(path:String,limit:Int):List<JSONObject>{
        val rows=mutableListOf<JSONObject>();var expected:Int?=null
        while(true){
            val offset=rows.size
            val v=json(url(path).addQueryParameter("X-Plex-Container-Start",offset.toString())
                .addQueryParameter("X-Plex-Container-Size",PAGE.toString()).build())
            val page=v.optJSONArray("Metadata")?:org.json.JSONArray()
            val total=v.optInt("totalSize",v.getInt("size"))
            require(total in 0..limit&&(expected==null||expected==total)&&v.optInt("offset",0)==offset&&v.getInt("size")==page.length()
                &&page.length()<=PAGE&&offset+page.length()<=total){"Incomplete Plex playlist page"}
            require(v.has("totalSize")||(offset==0&&page.length()<PAGE)){"Unconfirmed Plex playlist page"}
            expected=total
            for(i in 0 until page.length())rows.add(page.getJSONObject(i))
            if(rows.size==total)return rows
            require(page.length()>0){"Premature Plex playlist page end"}
        }
    }
    private fun playlistItems(id:String):List<String>{
        require(numeric.matches(id))
        return playlistRows("/playlists/"+id+"/items",10000).map{
            val item=it.optString("ratingKey")
            require(it.optString("type")=="track"&&numeric.matches(item)){"Unsupported Plex playlist item"}
            item
        }
    }
    fun playlists():List<JellyfinClient.PlaylistSnapshot>{
        val seen=HashSet<String>()
        return playlistRows("/playlists",1000).filter{it.optString("playlistType")=="audio"}.map{
            val id=it.optString("ratingKey")
            require(numeric.matches(id)&&seen.add(id)){"Invalid Plex playlist ID"}
            val items=playlistItems(id)
            require(!it.has("leafCount")||it.getInt("leafCount")==items.size){"Plex playlist changed during scan"}
            JellyfinClient.PlaylistSnapshot(id,it.optString("title").take(2048),items)
        }
    }
    fun createPlaylist(name:String,items:List<String>):String{
        require(name.isNotBlank()&&name.length<=100&&items.size in 1..200&&items.all{numeric.matches(it)}){"Invalid Plex playlist (maximum 200 tracks)"}
        val uri="server://"+identity()+"/com.plexapp.plugins.library/library/metadata/"+items.joinToString(",")
        val address=url("/playlists").addQueryParameter("type","audio").addQueryParameter("title",name)
            .addQueryParameter("smart","0").addQueryParameter("uri",uri).build()
        val request=Request.Builder().url(address).header("X-Plex-Token",token).header("X-Plex-Client-Identifier",device)
            .header("X-Plex-Product","Mytify").header("X-Plex-Platform","Android").header("Accept","application/json")
            .post(okhttp3.FormBody.Builder().build()).build()
        val response=try{client.newCall(request).execute()}catch(_:java.io.IOException){error("Plex playlist creation unconfirmed; refresh before retrying")}
        val body=response.use{require(it.isSuccessful){"Plex playlist creation unconfirmed; refresh before retrying"};bytes(it,1024*1024)}
        val rows=JSONObject(String(body,Charsets.UTF_8)).getJSONObject("MediaContainer").getJSONArray("Metadata")
        require(rows.length()==1){"Plex playlist creation unconfirmed"}
        val row=rows.getJSONObject(0);val id=row.optString("ratingKey")
        require(numeric.matches(id)&&row.optString("playlistType")=="audio"){"Plex playlist creation unconfirmed"}
        require(playlistItems(id)==items){"Plex playlist contents unconfirmed; refresh before retrying"}
        return id
    }
    fun artwork(key:String):ByteArray{
        require(artKey(key))
        val r=get(url(key).build(),"image/*")
        if(r.header("Content-Type")?.startsWith("image/")!=true){r.close();error("Invalid Plex artwork")}
        return bytes(r,4*1024*1024)
    }
    override fun size(id:String,expected:Long):Long{
        val total=readBytes(id,0,1,null).total
        require(expected==0L||total==expected){"Plex file size changed"}
        return total
    }
    override fun readBytes(id:String,start:Long,length:Int,expected:Long?):OriginalAudioBlock{
        require(partKey(id)&&start>=0&&length in 1..524288&&start<=Long.MAX_VALUE-length)
        val end=start+length-1
        val r=get(url(id).build(),"audio/*, application/octet-stream","bytes="+start+"-"+end)
        r.use{
            require(r.code==206){"Plex original byte ranges unavailable"}
            val total=JellyfinRanges.validate(r.header("Content-Range"),start,end,expected)
            require(r.header("Content-Encoding").let{it==null||it.equals("identity",true)}){"Encoded Plex response"}
            val kind=r.header("Content-Type").orEmpty().lowercase()
            require(!kind.contains("json")&&!kind.contains("xml")&&!kind.contains("html")&&!kind.startsWith("text/")){"Plex returned non-audio"}
            require(r.header("Content-Length").let{it==null||it.toLongOrNull()==length.toLong()}){"Wrong Plex Content-Length"}
            val data=bytes(r,length)
            require(data.size==length){"Truncated Plex file"}
            return OriginalAudioBlock(data,total)
        }
    }
}

internal data class PlexSettings(val name:String,val url:String,val machine:String){
    fun json()=obj("protocol" to "plex","name" to name,"url" to url,"domain" to machine)
    fun client(token:String,id:String)=PlexClient(url,token,sha(("mytify-plex-android\u0000"+id).toByteArray()))
    companion object{
        fun address(raw:String):String{
            val u=raw.trim().toHttpUrlOrNull()?:error("Invalid Plex address")
            require(u.scheme=="https"&&u.username.isEmpty()&&u.password.isEmpty()&&u.query==null&&u.fragment==null&&u.encodedPath=="/"){"Plex requires an HTTPS server origin"}
            return u.toString()
        }
        fun parse(j:JSONObject):PlexSettings{
            val machine=j.optString("domain")
            require(Regex("[A-Za-z0-9_.-]{1,128}").matches(machine)){"Missing Plex server identity"}
            return PlexSettings(j.optString("name").trim().take(80).ifEmpty{"Plex"},address(j.optString("url")),machine)
        }
    }
}
internal class PlexPrepared(val settings:PlexSettings,val token:String,val id:String)
internal fun preparePlex(context:android.content.Context,catalog:Catalog,existing:String?,config:JSONObject):PlexPrepared{
    val address=PlexSettings.address(config.optString("url"))
    val old=existing?.let{
        val j=catalog.sourceSettings(it)?:error("Missing Plex settings")
        require(j.optString("protocol")=="plex")
        PlexSettings.parse(j).also{s->require(s.url==address){"Add a new Plex source for a different server"}}
    }
    val token=if(config.has("password")&&!config.isNull("password"))config.getString("password")
        else existing?.let{Secrets.load(context,it)}?:error("Missing Plex token")
    val id=existing?:sha(("plex\u0000"+address).toByteArray())
    val name=config.optString("name").trim().take(80).ifEmpty{"Plex"}
    val provisional=PlexSettings(name,address,old?.machine.orEmpty())
    val client=provisional.client(token,id)
    val identity=client.identity()
    require(old==null||old.machine==identity){"Plex server identity changed"}
    require(config.optString("domain").let{it.isEmpty()||it==identity}){"Plex server identity changed"}
    client.sections()
    return PlexPrepared(provisional.copy(machine=identity),token,id)
}

/** One short-lived login session; account and server tokens never cross the Flutter bridge. */
internal object PlexCloud{
    private data class Server(val id:String,val name:String,val token:String,val urls:List<String>)
    private data class Session(val key:String,val device:String,val pin:String,val code:String,var expires:Long,
        var lastPoll:Long=0,var servers:List<Server>?=null)
    private var active:Session?=null
    private val valid=Regex("[A-Za-z0-9_.-]{1,8192}")
    private val client=OkHttpClient.Builder().connectTimeout(8,TimeUnit.SECONDS).callTimeout(20,TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    private fun now()=android.os.SystemClock.elapsedRealtime()
    private fun call(host:String,path:String,device:String,token:String?=null,post:Boolean=false):String{
        val b=Request.Builder().url("https://"+host+path).header("Accept","application/json")
            .header("X-Plex-Product","Mytify").header("X-Plex-Platform","Android").header("X-Plex-Client-Identifier",device)
        if(token!=null)b.header("X-Plex-Token",token)
        if(post)b.post(okhttp3.FormBody.Builder().build())
        val response=try{client.newCall(b.build()).execute()}catch(_:java.io.IOException){error("Plex account connection failed")}
        return response.use{
            require(it.isSuccessful){"Plex account HTTP "+it.code}
            val input=it.body?.byteStream()?:error("Empty Plex account response")
            val out=java.io.ByteArrayOutputStream()
            val buffer=ByteArray(16384)
            while(true){val n=input.read(buffer);if(n<0)break;require(n>0&&out.size()+n<=4*1024*1024){"Invalid Plex response"};out.write(buffer,0,n)}
            String(out.toByteArray(),Charsets.UTF_8)
        }
    }
    private fun servers(text:String):List<Server>{
        val rows=org.json.JSONArray(text)
        require(rows.length()<=1000)
        val out=mutableListOf<Server>()
        for(i in 0 until rows.length()){
            val row=rows.getJSONObject(i)
            if("server" !in row.optString("provides").split(',').map{it.trim()})continue
            val id=row.optString("clientIdentifier")
            val token=row.optString("accessToken").takeUnless{row.isNull("accessToken")}.orEmpty()
            if(!Regex("[A-Za-z0-9_.-]{1,128}").matches(id)||!valid.matches(token)||out.any{it.id==id})continue
            val connections=row.optJSONArray("connections")?:continue
            val candidates=(0 until minOf(32,connections.length())).mapNotNull{j->
                val c=connections.optJSONObject(j)?:return@mapNotNull null
                if(c.optBoolean("relay"))return@mapNotNull null
                val u=runCatching{PlexSettings.address(c.optString("uri"))}.getOrNull()?:return@mapNotNull null
                (!c.optBoolean("local")) to u
            }.sortedBy{if(it.first)1 else 0}.map{it.second}.distinct().take(4)
            if(candidates.isNotEmpty())out.add(Server(id,row.optString("name").take(80),token,candidates))
        }
        return out
    }
    @Synchronized fun action(context:android.content.Context,catalog:Catalog,args:JSONObject):JSONObject{
        if(active?.let{now()>=it.expires}==true)active=null
        val action=args.optString("action")
        if(action=="start"){
            active=null
            val key="mytify-plex-cloud-device-v1"
            val device=Secrets.load(context,key)?:java.util.UUID.randomUUID().toString().also{Secrets.store(context,key,it)}
            val p=JSONObject(call("plex.tv","/api/v2/pins?strong=true",device,post=true))
            val pin=p.optString("id");val code=p.optString("code")
            require(Regex("[0-9]{1,20}").matches(pin)&&Regex("[A-Za-z0-9_.-]{1,128}").matches(code)){"Invalid Plex PIN"}
            val seconds=p.optLong("expiresIn",300).coerceIn(1,600)
            val session=java.util.UUID.randomUUID().toString()
            val query="clientID="+android.net.Uri.encode(device)+"&code="+android.net.Uri.encode(code)+"&context%5Bdevice%5D%5Bproduct%5D=Mytify"
            active=Session(session,device,pin,code,now()+seconds*1000)
            return obj("session" to session,"url" to "https://app.plex.tv/auth#?$query","expiresIn" to seconds)
        }
        val key=args.optString("session")
        if(action=="cancel"){
            if(active?.key==key)active=null
            return obj("ok" to true)
        }
        val s=active?.takeIf{it.key==key}?:error("Plex sign-in expired")
        if(action=="poll"){
            if(s.servers==null){
                if(now()-s.lastPoll<1000)return obj("pending" to true)
                s.lastPoll=now()
                val p=JSONObject(call("plex.tv","/api/v2/pins/"+s.pin,s.device))
                require(p.optString("id")==s.pin&&p.optString("code")==s.code){"Unexpected Plex PIN"}
                val token=p.optString("authToken").takeUnless{p.isNull("authToken")}.orEmpty()
                if(token.isEmpty())return obj("pending" to true)
                require(valid.matches(token)){"Unsupported Plex token"}
                s.servers=servers(call("clients.plex.tv","/api/v2/resources?includeHttps=1&includeRelay=0&includeIPv6=1",s.device,token))
                s.expires=now()+300000
            }
            return obj("pending" to false,"servers" to org.json.JSONArray(s.servers!!.map{obj("id" to it.id,"name" to it.name)}))
        }
        if(action=="connect"){
            val server=s.servers?.firstOrNull{it.id==args.optString("server")}?:error("Select a Plex server")
            for(url in server.urls){
                val config=obj("protocol" to "plex","name" to server.name,"url" to url,"domain" to server.id,"password" to server.token)
                val ready=runCatching{
                    val p=preparePlex(context,catalog,null,config)
                    p.settings.client(p.token,p.id).sections().isNotEmpty()
                }.getOrDefault(false)
                if(!ready)continue
                val id=catalog.saveNetwork(null,config)
                active=null
                return obj("id" to id)
            }
            error("No reachable HTTPS Plex music library")
        }
        error("Unknown Plex sign-in operation")
    }
}

internal object PlexSyncLock
