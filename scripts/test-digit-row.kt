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
