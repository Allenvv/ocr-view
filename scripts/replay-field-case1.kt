package com.lab.pm25_capture

import java.io.File
import javax.imageio.ImageIO

private fun read(file:File):ScreenPixels {
    val im=ImageIO.read(file)
    return ScreenPixels(im.width,im.height,im.getRGB(0,0,im.width,im.height,null,0,im.width))
}

/** Replay the archived geometry and incomplete-frame gate, not OCR accuracy or phone timing. */
fun main(args:Array<String>) {
    val root=File(args.firstOrNull() ?: "docs/用例实测问题点1")
    val slots=File(root,"frames").listFiles()!!.sortedBy { it.name }
    for (roi in 1..2) {
        var lock:RowPose.Lock?=null
        var misses=0
        var locked=0
        var admittedToInference=0
        var noFit=0
        val angles=mutableMapOf<Int,Int>()
        for(slot in slots) {
            val files=File(slot,"roi-$roi").listFiles()!!.filter { it.name.endsWith("-outer.png") }.sortedBy { it.name }
            val images=files.map(::read)
            val current=lock ?: RowPose.confirm(images)
            if(current==null) { noFit++; continue }
            locked++
            angles.merge(current.pose.angle,1,Int::plus)
            val complete=images.map { current.observe(current.pose.rectify(it))!=null }
            if(complete.any { it }) {
                misses=0
                admittedToInference++
            } else misses++
            lock=if(misses>=2) null else current
            if(lock==null) misses=0
            if(slot.name in listOf("1796030143950","1796030144950","1796030155950","1796030171950")) {
                println("ROI$roi ${slot.name} angle=${current.pose.angle} box=${current.box} complete=$complete")
            }
        }
        println("ROI$roi: slots=${slots.size} locked=$locked complete=$admittedToInference noFit=$noFit angles=$angles")
    }
}
