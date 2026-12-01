package com.lab.pm25_capture

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.*

// All coordinates are in the original 1200x2670 screenshot; exclude painted ROI strokes.
private data class Fixture(val file:String,val text:String,val preview:List<Int>,val roi:List<Int>,val ink:List<Int>)
private val fixtures=listOf(
    Fixture("横屏未定位.jpg","52",listOf(96,1146,1104,1713),listOf(364,1287,555,1436),listOf(399,1311,508,1386)),
    Fixture("竖屏未定位.jpg","39",listOf(245,1113,954,2371),listOf(483,1702,675,1873),listOf(525,1750,634,1828)),
)
private fun write(p:ScreenPixels,file:File) {
    val img=BufferedImage(p.w,p.h,BufferedImage.TYPE_INT_RGB)
    img.setRGB(0,0,p.w,p.h,p.rgb,0,p.w)
    ImageIO.write(img,"png",file)
}
// Independently re-encode the preview as raw YUV420 with a rotation tag.
private fun frame(img:BufferedImage, turns:Int,sensor:Int):LumaFrame {
    val w=if(turns%2==0) img.width else img.height
    val h=if(turns%2==0) img.height else img.width
    val chroma=ByteArray(((w+1)/2)*((h+1)/2)) { 128.toByte() }
    val y=ByteArray(w*h) { i ->
        val a=i%w; val b=i/w
        val (x,v)=when(turns) {1->h-1-b to a;2->w-1-a to h-1-b;3->b to w-1-a;else->a to b}
        val rgb=img.getRGB(x,v)
        val gray=(77*(rgb shr 16 and 255)+150*(rgb shr 8 and 255)+29*(rgb and 255)) shr 8
        (16+(gray*219/255.0).roundToInt()).toByte()
    }
    return LumaFrame(y,chroma,chroma,w,h,sensor*90,0,0,0,w,h,0,0,false)
}

fun main(args:Array<String>) {
    val root=File(args.getOrNull(0) ?: "docs/用例实测问题点2")
    val out=File(args.getOrNull(1) ?: System.getProperty("java.io.tmpdir")).also { it.mkdirs() }
    for(f in fixtures) {
        val all=ImageIO.read(File(root,f.file))
        val (l,t,r,b)=f.preview
        val img=all.getSubimage(l,t,r-l,b-t)
        val (rl,rt,rr,rb)=f.roi
        val x0=(rl-l).toDouble()/img.width; val x1=(rr-l).toDouble()/img.width
        val y0=(rt-t).toDouble()/img.height; val y1=(rb-t).toDouble()/img.height
        val corners=listOf(x0 to y0,x1 to y0,x1 to y1,x0 to y1)
        var reference:ScreenPixels?=null
        for(display in 0..3) for(sensor in 0..3) {
            val normalized=corners.map { (x,y) -> when(display) {1->y to 1-x;2->1-x to 1-y;3->1-y to x;else->x to y} }
            val outer=mapOf("deviceId" to "DEV01","l" to normalized.minOf{it.first},"r" to normalized.maxOf{it.first},
                "t" to normalized.minOf{it.second},"b" to normalized.maxOf{it.second})
            val analyzed=frame(img,(sensor+display)%4,sensor)
            // raw -> canonical needs sensor turns; canonical -> preview needs display turns.
            val roi=analyzed.screenPixels(outer,display,160,exact=true)
            check(RowPose.confirm(listOf(roi,roi))==null) { "fixed-three must reject ${f.text}" }
            check(IntegerRow.confirm(listOf(roi)) { true }==null)
            val fit=checkNotNull(IntegerRow.confirm(listOf(roi,roi.copy(rgb=roi.rgb.copyOf()))) { true }) { "${f.file} sensor=$sensor display=$display" }
            check(fit.digits==2 && fit.pose.angle==0) { "${f.file} ${fit.digits} ${fit.pose.angle}" }
            val mapped=innerRegion(outer,display,fit.quad())["quad"] as List<*>
            val previewQuad=mapped.map { point ->
                val (x,y)=(point as List<*>).map { it as Double }
                val (u,v)=when(display) {1->1-y to x;2->1-x to 1-y;3->y to 1-x;else->x to y}
                (l+u*img.width) to (t+v*img.height)
            }
            check(previewQuad[0].first<=f.ink[0]+2 && previewQuad[0].second<=f.ink[1]+2 &&
                previewQuad[2].first>=f.ink[2]-2 && previewQuad[2].second>=f.ink[3]-2) { "${f.file} $previewQuad" }
            val crop=fit.crop()
            val ref=reference
            if(ref==null) {
                reference=crop
                write(crop,File(out,"case2-${f.text}.png"))
                val overlay=BufferedImage(rr-rl,rb-rt,BufferedImage.TYPE_INT_RGB)
                val g=overlay.createGraphics()
                g.drawImage(all.getSubimage(rl,rt,rr-rl,rb-rt),0,0,null)
                g.color=Color.GREEN;g.stroke=BasicStroke(2f)
                g.drawPolygon(previewQuad.map { (x,_)-> (x-rl).roundToInt() }.toIntArray(),
                    previewQuad.map { (_,y)-> (y-rt).roundToInt() }.toIntArray(),4)
                g.dispose()
                ImageIO.write(overlay,"png",File(out,"case2-${f.text}-overlay.png"))
            }
            else {
                // Bilinear interpolation can differ by one intensity level after a transform.
                check(ref.w==crop.w && ref.h==crop.h && ref.rgb.indices.all { i ->
                    abs((ref.rgb[i] and 255)-(crop.rgb[i] and 255))<=1
                }) { "crop changed for ${f.text}: $sensor/$display" }
            }
        }
        println("${f.file}: ${f.text}, all 16 sensor/display rotations map to the same complete crop")
    }
    fun display(text:String,left:Int=32):ScreenPixels {
        val image=BufferedImage(160,90,BufferedImage.TYPE_INT_RGB)
        val g=image.createGraphics()
        g.color=Color.WHITE;g.font=Font(Font.SANS_SERIF,Font.BOLD,44)
        g.drawString(text,left,60);g.dispose()
        return ScreenPixels(image.width,image.height,image.getRGB(0,0,image.width,image.height,null,0,image.width))
    }
    val one=checkNotNull(IntegerRow.observe(display("0"),RowPose(0)))
    val three=checkNotNull(IntegerRow.observe(display("103"),RowPose(0)))
    check(one.digits==1 && three.digits==3 && IntegerRow.sameRow(one,three))
    check(IntegerRow.observe(display("52",-10),RowPose(0))==null)
    check(IntegerRow.accepts("0",1) && IntegerRow.accepts("052",3))
    check(!IntegerRow.accepts("5",2) && !IntegerRow.accepts("5.2",2))
}
