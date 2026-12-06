package pl.mytify.mytify

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import org.json.JSONArray

/** SDK-owned route discovery and connection; callbacks are main-thread only. */
internal class CastRoutes(
    context:Context,
    private val connected:(String,CastSession)->Unit,
    private val ended:()->Unit,
    private val failed:(String)->Unit,
):AutoCloseable{
    private val handler=Handler(Looper.getMainLooper())
    private val cast=CastContext.getSharedInstance(context)
    private val router=MediaRouter.getInstance(context)
    private val selector = cast.mergedSelector ?: MediaRouteSelector.EMPTY
    private val manager=cast.sessionManager
    private var pending:String?=null
    private var active:String?=null
    private var closed=false
    @Volatile private var discovered:List<Pair<String,String>> = emptyList()
    private fun id(route:MediaRouter.RouteInfo)="cast:"+route.id
    private fun refresh(){
        discovered=router.routes.filter{it.isEnabled&&it.matchesSelector(selector)&&CastDevice.getFromBundle(it.extras)!=null}
            .map{id(it) to it.name.toString()}
    }
    private val callback=object:MediaRouter.Callback(){
        override fun onRouteAdded(router:MediaRouter,route:MediaRouter.RouteInfo){refresh()}
        override fun onRouteRemoved(router:MediaRouter,route:MediaRouter.RouteInfo){refresh()}
        override fun onRouteChanged(router:MediaRouter,route:MediaRouter.RouteInfo){refresh()}
    }
    private val timeout=Runnable{
        if(pending!=null){
            pending=null
            manager.endCurrentSession(true)
            failed("Cast connection timed out")
        }
    }
    private fun started(session:CastSession){
        val requested=pending?:return
        if(closed)return
        val route=router.selectedRoute
        val device=CastDevice.getFromBundle(route.extras)
        if(id(route)!=requested||device?.deviceId!=session.castDevice?.deviceId){
            failure("Cast receiver changed");return
        }
        pending=null
        handler.removeCallbacks(timeout)
        active=requested
        try{connected(requested,session)}
        catch(e:Exception){active=null;manager.endCurrentSession(true);failed("Could not start Cast playback: "+(e.message?:""))}
    }
    private fun failure(message:String){
        if(pending==null)return
        pending=null;handler.removeCallbacks(timeout)
        failed(message)
    }
    private val listener=object:SessionManagerListener<CastSession>{
        override fun onSessionStarting(session:CastSession){}
        override fun onSessionStarted(session:CastSession,sessionId:String){started(session)}
        override fun onSessionStartFailed(session:CastSession,error:Int){failure("Cast connection failed ($error)")}
        override fun onSessionEnding(session:CastSession){}
        override fun onSessionEnded(session:CastSession,error:Int){
            if(active!=null){active=null;ended()}else if(pending!=null)failure("Cast disconnected ($error)")
        }
        override fun onSessionResuming(session:CastSession,sessionId:String){}
        override fun onSessionResumed(session:CastSession,wasSuspended:Boolean){started(session)}
        override fun onSessionResumeFailed(session:CastSession,error:Int){failure("Cast resume failed ($error)");if(active!=null){active=null;ended()}}
        override fun onSessionSuspended(session:CastSession,reason:Int){}
    }
    init{
        manager.addSessionManagerListener(listener,CastSession::class.java)
        router.addCallback(selector,callback,MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
        refresh()
    }
    fun entries()=discovered.map{(id,name)->obj("id" to id,"name" to name)}
    fun select(id:String){
        check(!closed&&pending==null&&active==null){"Disconnect the current Cast receiver first"}
        val route=router.routes.firstOrNull{this.id(it)==id&&it.isEnabled&&it.matchesSelector(selector)&&CastDevice.getFromBundle(it.extras)!=null}
            ?:error("Cast receiver unavailable")
        pending=id;handler.postDelayed(timeout,20000)
        val current=manager.currentCastSession
        if(current?.isConnected==true&&router.selectedRoute==route){started(current);return}
        route.select()
    }
    fun disconnect(){
        pending=null;active=null;handler.removeCallbacks(timeout)
        manager.endCurrentSession(true)
    }
    override fun close(){
        closed=true;pending=null;active=null
        handler.removeCallbacks(timeout)
        router.removeCallback(callback)
        manager.removeSessionManagerListener(listener,CastSession::class.java)
    }
}
