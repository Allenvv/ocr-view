package com.lab.pm25_capture

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/** Replay the 18 available outer PNGs; archived OCR orientation is three quarter turns. */
fun main(args:Array<String>) {
    val root=File(args.getOrNull(0) ?: "docs/实测问题点5/Frame")
    val output=args.getOrNull(1)?.let(::File)?.apply { mkdirs() }
    val slots=listOf("1796121903324","1796121930324","1796122066324")
    check(root.walkTopDown().count { it.name.endsWith("-outer.png") }==18)
    for(slot in slots) for(roi in 1..2) {
        val frames=(0..2).map { i ->
            val im=ImageIO.read(File(root,"$slot/roi-$roi/frame-$i-outer.png"))
            val p=ScreenPixels(im.width,im.height,im.getRGB(0,0,im.width,im.height,null,0,im.width))
            val upright=ScreenPixels(p.h,p.w,IntArray(p.w*p.h) { k -> p.rgb[(k%p.h)*p.w+p.w-1-k/p.h] })
            val scale=minOf(1.0,160.0/maxOf(upright.w,upright.h))
            val w=(upright.w*scale).roundToInt(); val h=(upright.h*scale).roundToInt()
            if(w==upright.w && h==upright.h) upright else ScreenPixels(w,h,IntArray(w*h) { k ->
                upright.color((k%w+.5)*upright.w/w,(k/w+.5)*upright.h/h)
            })
        }
        val anchor=IntegerRow.confirm(frames) { true }
        val tracked=anchor?.let { IntegerRow.trackRound(frames,it) { true } }.orEmpty()
        val fits=tracked.map { it.fit }
        fun missingLead(i:Int)=fits[i]?.let { short -> fits.any { it!=null && IntegerRow.looksTruncated(short,it) } }==true
        if(slot=="1796121903324" && roi==1) {
            check(anchor!=null && IntegerRow.follow(frames[0],anchor){true}==null)
            check(tracked.map { it.recovered }==listOf(true,false,false))
            check(fits.map { it?.digits }==listOf(3,2,3))
            check((0..2).map(::missingLead)==listOf(false,true,false))
            // Hypothetical duplicate flicker frames cannot outvote same-cycle wider geometry,
            // even if OCR could not read the wide frame.
            val conflict=listOf("661","59","659").mapIndexed { i,text ->
                ScreenReadConsensus.Candidate(text,.99,!missingLead(i))
            }
            check(ScreenReadConsensus.decide(conflict,.6).winner<0)
            val wide=ScreenReadConsensus.Candidate("",0.0,false)
            val short=ScreenReadConsensus.Candidate("59",.99,!missingLead(1))
            check(ScreenReadConsensus.decide(listOf(wide,short,short),.6).winner<0)
            val twiceVisible=listOf(frames[1],frames[1],frames[1])
            check(IntegerRow.trackRound(twiceVisible,anchor){true}.all { it.fit?.digits==2 && !it.recovered })
            check(IntegerRow.trackRound(frames,anchor){false}.all { it.fit==null })
        }
        if(slot=="1796121930324") check(fits.count { it!=null }<2) { "Clipped/unstable geometry must not yield agreement" }
        if(slot=="1796122066324") check(fits.all { it?.digits==3 } && fits.size==3 && tracked.none { it.recovered })
        for((i,fit) in fits.withIndex()) {
            if(fit==null) continue
            check(fit.quad().all { (x,y) -> x in 0.0..1.0 && y in 0.0..1.0 })
            if(output!=null) {
                val crop=fit.crop()
                val image=BufferedImage(crop.w,crop.h,BufferedImage.TYPE_INT_RGB)
                image.setRGB(0,0,crop.w,crop.h,crop.rgb,0,crop.w)
                ImageIO.write(image,"png",File(output,"$slot-roi-$roi-frame-$i.png"))
            }
        }
        println("$slot roi-$roi: ${fits.map { it?.digits }}")
    }
    println("6 ROI rounds / 18 outer PNGs; geometry, dropout admission and budget checks passed")
}
