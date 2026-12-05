package pl.mytify.mytify

/** Pure startup state: unknown route never permits music. Pause cancels timeout. */
internal class UsbRouteGate(private val timeoutMs:Long=3000L) {
    enum class Result { WAIT, ALLOW, TIMEOUT }
    private var since:Long?=null
    fun reset(){since=null}
    fun check(confirmed:Boolean,playing:Boolean,nowMs:Long):Result {
        if(confirmed){reset();return Result.ALLOW}
        if(!playing){reset();return Result.WAIT}
        val start=since ?: nowMs.also{since=it}
        return if(nowMs-start>=timeoutMs)Result.TIMEOUT else Result.WAIT
    }
}
