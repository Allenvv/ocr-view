package com.lab.pm25_capture

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.roundToInt

fun main(args:Array<String>) {
    val root=File(args.getOrNull(0) ?: "docs/实测问题点3")
    val output=args.getOrNull(1)?.let(::File)?.apply { mkdirs() }
    val mustRead=mapOf("1796090679853" to 3,"1796090714853" to 3,"1796090720853" to 2,"1796090735853" to 3,
        "1796090745853" to 3,"1796090757853" to 3)
    val mustReject=setOf("1796090687853","1796090688853","1796090692853","1796090698853","1796090710853")
    val slots=requireNotNull(File(root,"frames").listFiles()) { "Missing field fixtures: $root" }
        .filter { it.isDirectory }.sortedBy { it.name }
    check(slots.size==81 && slots.map { it.name }.containsAll(mustRead.keys+mustReject)) { "Incomplete field fixtures" }
    for(slot in slots) {
        val fits=File(slot,"roi-1").listFiles()!!.filter { it.name.endsWith("-outer.png") }.sortedBy { it.name }.map {
            val im=ImageIO.read(it)
            val source=ScreenPixels(im.width,im.height,im.getRGB(0,0,im.width,im.height,null,0,im.width))
            val scale=minOf(1.0,160.0/maxOf(source.w,source.h))
            val w=(source.w*scale).roundToInt(); val h=(source.h*scale).roundToInt()
            val raster=ScreenPixels(w,h,IntArray(w*h) { i -> source.color((i%w+.5)*source.w/w,(i/w+.5)*source.h/h) })
            raster to it.name.substringBefore("-outer")
        }
        check(fits.size==3) { "${slot.name}: expected three source frames" }
        val anchor=IntegerRow.confirm(fits.map { it.first }) { true }
        val rows=fits.map { (r,name) ->
            val fit=anchor?.let { IntegerRow.follow(r,it) { true } }
            if(fit!=null && output!=null) {
                val crop=fit.crop()
                val image=BufferedImage(crop.w,crop.h,BufferedImage.TYPE_INT_RGB)
                image.setRGB(0,0,crop.w,crop.h,crop.rgb,0,crop.w)
                ImageIO.write(image,"png",File(output,"${slot.name}-$name.png"))
            }
            fit
        }
        check(rows.filterNotNull().all { it.quad().all { (x,y)->x in 0.0..1.0 && y in 0.0..1.0 } })
        println("${slot.name} ${rows.joinToString { it?.let { "${it.digits}@${it.pose.angle}" } ?: "-" }}")
        mustRead[slot.name]?.let { expected -> check(rows.count { it?.digits==expected }>=2) { "${slot.name}: expected $expected full glyphs" } }
        if(slot.name=="1796090757853") check(rows.all { it!=null && it.digits==3 && it.pose.angle in -36..-28 }) {
            "${slot.name}: expected an oblique full-row crop of 305 in every frame"
        }
        if(slot.name in mustReject) check(rows.all { it==null }) { "${slot.name}: clipped source row was accepted" }
    }
}
