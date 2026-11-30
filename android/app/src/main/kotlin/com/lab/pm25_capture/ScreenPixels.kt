package com.lab.pm25_capture

import kotlin.math.*

internal data class ScreenPixels(val w: Int,val h: Int,val rgb: IntArray) {
    fun locate() = DigitRow.locate(w,h,rgb)
}

internal fun LumaFrame.screenPixels(roi: Map<*,*>, turns: Int, limit: Int, exact: Boolean = false): ScreenPixels {
    val l=(roi["l"] as Number).toDouble(); val t=(roi["t"] as Number).toDouble()
    val r=(roi["r"] as Number).toDouble(); val b=(roi["b"] as Number).toDouble()
    require(l in 0.0..<r && t in 0.0..<b && r<=1 && b<=1)
    val rw=(r-l)*uprightWidth; val rh=(b-t)*uprightHeight
    val scale=min(1.0,limit/max(rw,rh))
    val w=(scale*(if (turns%2==0) rw else rh)).roundToInt().coerceAtLeast(1)
    val h=(scale*(if (turns%2==0) rh else rw)).roundToInt().coerceAtLeast(1)
    return ScreenPixels(w,h,IntArray(w*h) { i ->
        val x=(i%w+.5)/w; val y=(i/w+.5)/h
        val u=l+(r-l)*inverseX(turns,x,y); val v=t+(b-t)*inverseY(turns,x,y)
        0xff000000.toInt() or (if(exact) interpolatedColor(u,v) else nearestColor(u,v))
    })
}

internal fun innerRegion(outer: Map<*,*>,turns: Int,p: ScreenPixels,box: DigitRow.Box): Map<String,Any> {
    val x1=box.l.toDouble()/p.w; val x2=box.r.toDouble()/p.w
    val y1=box.t.toDouble()/p.h; val y2=box.b.toDouble()/p.h
    val xs=listOf(inverseX(turns,x1,y1),inverseX(turns,x2,y2))
    val ys=listOf(inverseY(turns,x1,y1),inverseY(turns,x2,y2))
    val l=(outer["l"] as Number).toDouble(); val t=(outer["t"] as Number).toDouble()
    val r=(outer["r"] as Number).toDouble(); val b=(outer["b"] as Number).toDouble()
    return mapOf("deviceId" to (outer["deviceId"] as String),"l" to l+(r-l)*xs.min(),"t" to t+(b-t)*ys.min(),
        "r" to l+(r-l)*xs.max(),"b" to t+(b-t)*ys.max())
}
