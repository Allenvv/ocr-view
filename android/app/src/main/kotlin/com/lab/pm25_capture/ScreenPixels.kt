package com.lab.pm25_capture

import kotlin.math.*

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

internal fun innerRegion(outer: Map<*,*>,turns: Int,quad:List<Pair<Double,Double>>): Map<String,Any> {
    val l=(outer["l"] as Number).toDouble(); val t=(outer["t"] as Number).toDouble()
    val r=(outer["r"] as Number).toDouble(); val b=(outer["b"] as Number).toDouble()
    val vertices=quad.map { (u,v) -> listOf(l+(r-l)*inverseX(turns,u,v),t+(b-t)*inverseY(turns,u,v)) }
    return mapOf("deviceId" to (outer["deviceId"] as String),"l" to vertices.minOf { it[0] },"t" to vertices.minOf { it[1] },
        "r" to vertices.maxOf { it[0] },"b" to vertices.maxOf { it[1] },"quad" to vertices)
}
