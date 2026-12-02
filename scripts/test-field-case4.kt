package com.lab.pm25_capture

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/** Geometry-only replay of the archived portrait outer crops; no camera/latency simulation. */
fun main(args:Array<String>) {
    val root=File(args.getOrNull(0) ?: "docs/用例实测问题点4/实测问题点4")
    val output=args.getOrNull(1)?.let(::File)?.apply { mkdirs() }
    val slots=requireNotNull(File(root,"frames").listFiles()) { "Missing field fixtures: $root" }
        .filter { it.isDirectory }.sortedBy { it.name }
    check(slots.size==36)
    val complete=setOf("1796104399767-roi-1", "1796104435767-roi-2", "1796104609767-roi-3", "1796104679767-roi-4")
    val clipped=setOf("1796104591767-roi-2", "1796104592767-roi-4")
    var located=0
    var oldLocated=0
    var checked=0
    for(slot in slots) for(index in 1..4) {
        val id="${slot.name}-roi-$index"
        val sources=(0..2).map { frame ->
            val im=ImageIO.read(File(slot,"roi-$index/frame-$frame-outer.png"))
            val source=ScreenPixels(im.width,im.height,im.getRGB(0,0,im.width,im.height,null,0,im.width))
            val scale=minOf(1.0,160.0/maxOf(source.w,source.h))
            val w=(source.w*scale).roundToInt(); val h=(source.h*scale).roundToInt()
            if(w==source.w && h==source.h) source else ScreenPixels(w,h,IntArray(w*h) { i ->
                source.color((i%w+.5)*source.w/w,(i/w+.5)*source.h/h)
            })
        }
        val old=IntegerRow.confirm(sources) { true }
        if(old!=null && sources.count { IntegerRow.follow(it,old) { true }?.digits==3 }>=2) oldLocated++
        val reference=IntegerRow.confirmLed(sources) { true }
        val fits=sources.map { source -> reference?.let { IntegerRow.follow(source,it) { true } } }
        val count=fits.count { it!=null }
        if(count>=2) located++
        if(id in complete) { check(count>=2) { "$id: expected complete three-glyph geometry" }; checked++ }
        if(id in clipped) { check(count==0) { "$id: source-edge crop falsely accepted" }; checked++ }
        if(id=="1796104483767-roi-1") {
            check(fits[0]==null && fits[1]!=null && fits[2]!=null) { "$id: blanked first digit must not vote" }
        }
        if(id=="1796104569767-roi-1") {
            check(count<2) { "$id: the majority flickered frames must not yield a short read" }
        }
        for((i,fit) in fits.withIndex()) if(fit!=null) {
            check(fit.digits==3 && fit.quad().all { (x,y) -> x in 0.0..1.0 && y in 0.0..1.0 })
            if(output!=null) {
                val crop=fit.crop()
                for((kind,pixels) in listOf("rectified" to crop,"rec" to LedRow.recRaster(crop))) {
                    val image=BufferedImage(pixels.w,pixels.h,BufferedImage.TYPE_INT_RGB)
                    image.setRGB(0,0,pixels.w,pixels.h,pixels.rgb,0,pixels.w)
                    ImageIO.write(image,"png",File(output,"$id-$i-$kind.png"))
                }
            }
        }
        println("$id ${reference?.pose?.angle ?: "-"} ${fits.joinToString(",") { it?.pose?.angle?.toString() ?: "-" }}")
    }
    check(checked==complete.size+clipped.size)
    println("${slots.size*4} ROI rounds / ${slots.size*12} images; full geometry >=2 frames: LED=$located, v6=$oldLocated")
}
