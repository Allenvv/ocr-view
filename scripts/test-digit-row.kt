package com.lab.pm25_capture

import java.io.File
import javax.imageio.ImageIO

fun main(args: Array<String>) {
    val images=File(args.firstOrNull() ?: "docs/ocr-field-diagnostics-2026-11-30/images")
    for ((name,truth) in listOf("roi-1405.png" to "014", "roi-1426.png" to "013", "panel-015.jpg" to "015")) {
        val real=ImageIO.read(File(images,name))
        val image=if(truth=="015") real.getSubimage(375,622,472,263) else real
        val scale=minOf(1.0,320.0/maxOf(image.width,image.height)); val w=(image.width*scale).toInt(); val h=(image.height*scale).toInt()
        val rgb=IntArray(w*h) { i -> image.getRGB(i%w*image.width/w,i/w*image.height/h) }
        val hit=checkNotNull(DigitRow.locate(w,h,rgb)) { "did not locate $name" }
        if(truth=="014") check(hit.box.t>=43 && hit.box.b<=89)
        if(truth=="013") check(hit.box.t>=14 && hit.box.b<=116)
        val (l,t,r,b)=hit.box
        val cropped=IntArray((r-l)*(b-t)) { i -> rgb[(i/(r-l)+t)*w+i%(r-l)+l] }
        val digits=checkNotNull(DigitRow.locate(r-l,b-t,cropped))
        check(DigitRow.decodeSegments(r-l,b-t,cropped,digits)==truth) { "failed segment decode for $name" }
        check(DigitRow.oneOrSeven(r-l,b-t,cropped,digits,1)=='1')
        val pose=checkNotNull(RowPose.locate(ScreenPixels(w,h,rgb)))
        val normalized=pose.image.crop(pose.hit.box)
        val shape=pose.pose.cropHit(normalized,pose.hit,pose.hit.box)
        check(DigitRow.decodeSegments(normalized.w,normalized.h,normalized.rgb,shape)==truth) { "row pose regressed $name angle=${pose.pose.angle} box=${pose.hit.box} decoded=${DigitRow.decodeSegments(normalized.w,normalized.h,normalized.rgb,shape)} zero=$hit" }
    }
    val followup=File("docs/ocr-field-followup-2026-11-30/images")
    for (name in listOf("dev01-886.png","dev02-886.png")) {
        val raw=ImageIO.read(File(followup,name))
        val pixels=ScreenPixels(raw.width,raw.height,raw.getRGB(0,0,raw.width,raw.height,null,0,raw.width))
        val fit=checkNotNull(RowPose.locate(pixels)) { "field fixture not located: $name" }
        val crop=fit.image.crop(fit.hit.box)
        val row=fit.pose.relativeHit(fit.hit,fit.hit.box)
        if(name.startsWith("dev02")) {
            check(fit.pose.angle<0 && crop.w>=36) { "DEV02 tilt or full three-digit extent was lost" }
            check(fit.pose.quad(fit.hit.box,fit.image).all { (x,y)-> x in 0.0..1.0 && y in 0.0..1.0 })
        }
        val text=DigitRow.decodeSegments(crop.w,crop.h,crop.rgb,row)
        println("$name angle=${fit.pose.angle}, box=${fit.hit.box}, decoded=$text")
        val output=java.awt.image.BufferedImage(crop.w,crop.h,java.awt.image.BufferedImage.TYPE_INT_RGB)
        output.setRGB(0,0,crop.w,crop.h,crop.rgb,0,crop.w)
        ImageIO.write(output,"png",File(System.getProperty("java.io.tmpdir"),"rectified-$name"))
    }
    // Synthetic independent check: a real seven has a lit top bar in its own cell, not on the labels.
    val w=155; val h=82; val pixels=IntArray(w*h)
    fun rect(l:Int,t:Int,r:Int,b:Int) { for(y in t until b) for(x in l until r) pixels[y*w+x]=0xffffff }
    fun digit(left:Int,glyph:String) {
        val segments=listOf(
            intArrayOf(5,0,25,4), intArrayOf(0,5,4,26), intArrayOf(5,28,25,32),
            intArrayOf(5,56,25,60), intArrayOf(0,34,4,55), intArrayOf(26,34,30,55), intArrayOf(26,5,30,26))
        segments.forEachIndexed { i,b -> if (glyph[i]=='1') rect(left+b[0],10+b[1],left+b[2],10+b[3]) }
    }
    digit(15,"1101111"); digit(60,"1000011"); digit(105,"1011011")
    val hit=checkNotNull(DigitRow.locate(w,h,pixels))
    check(DigitRow.decodeSegments(w,h,pixels,hit)=="073")
    check(DigitRow.oneOrSeven(w,h,pixels,hit,1)=='7')
    check(DigitRow.locate(w,h,IntArray(w*h))==null)
    check(RowPose.locate(ScreenPixels(w,h,IntArray(w*h){0xff686868.toInt()}))==null)
    for(angle in listOf(-16,16)) {
        val padded=ScreenPixels(w+40,h+40,IntArray((w+40)*(h+40)) { i ->
            val x=i%(w+40)-20; val y=i/(w+40)-20
            if(x in 0 until w && y in 0 until h) pixels[y*w+x] else 0
        })
        val rotated=RowPose(angle).rectify(padded)
        val fit=checkNotNull(RowPose.locate(rotated)) { "tilted genuine 07x at $angle" }
        check(kotlin.math.abs(fit.pose.angle+angle)<=8)
    }
    val complete=ScreenPixels(w,h,pixels)
    val twoDigits=ScreenPixels(w,h,IntArray(w*h) { i -> if(i%w<52) 0 else pixels[i] })
    check(RowPose.confirm(listOf(complete))==null)
    check(RowPose.confirm(listOf(twoDigits,complete,twoDigits))==null)
    val rowLock=checkNotNull(RowPose.confirm(listOf(twoDigits,complete,ScreenPixels(w,h,pixels.copyOf()))))
    check(rowLock.observe(rowLock.pose.rectify(twoDigits))==null)
    check(rowLock.observe(rowLock.pose.rectify(complete))!=null)
    check(rowLock.pose.quad(rowLock.box,complete).all { (x,y)-> x in 0.0..1.0 && y in 0.0..1.0 })
    val trapezoid=DigitRow.Hit(DigitRow.Box(8,17,112,86),listOf(DigitRow.Box(10,18,38,83),DigitRow.Box(48,21,76,79),DigitRow.Box(84,24,110,75)),1.0)
    val pose=RowPose(0).refine(trapezoid,trapezoid.copy())
    check(pose.kind=="perspective")
    val quad=pose.quad(trapezoid.box,ScreenPixels(128,100,IntArray(12800)))
    check(quad[0].second<quad[1].second && quad[3].second>quad[2].second)
    check(RowPose(0).refine(trapezoid,trapezoid.copy(digits=hit.digits)).kind=="identity")
    check(!DigitRow.consistent(hit.box,hit.box.copy(l=hit.box.l+20)))
    check(FieldReadDecision.resolve("073","013",listOf(null,'1',null),listOf("013"))=="013")
    check(FieldReadDecision.resolve("073","073",listOf(null,'7',null),listOf("073"))=="073")
    check(FieldReadDecision.resolve("073","013",listOf(null,'1',null),emptyList())==null)
    check(FieldReadDecision.resolve("0.14","014",listOf(null,'1',null),listOf("014"))=="014")
    check(FieldReadDecision.resolve("0.14",null,null,listOf("014"))==null)
    check(FieldReadDecision.resolve("014","014",listOf(null,'1',null),listOf("015"))==null)
    check(FieldReadDecision.resolve("04","014",listOf(null,'1',null),listOf("014"))==null)
    println("Digit row fixtures, genuine 07x, missing strokes and frame conflict checks passed")
}
