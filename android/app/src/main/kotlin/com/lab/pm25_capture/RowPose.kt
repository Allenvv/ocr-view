package com.lab.pm25_capture

import kotlin.math.*

internal data class ScreenPixels(val w: Int,val h: Int,val rgb: IntArray) {
    fun locate() = DigitRow.locate(w,h,rgb)

    fun crop(box: DigitRow.Box) = ScreenPixels(box.w,box.h,IntArray(box.w*box.h) { i ->
        rgb[(box.t+i/box.w)*w+box.l+i%box.w]
    })

    fun color(x: Double, y: Double): Int {
        if (x < 0 || y < 0 || x >= w || y >= h) return 0xff000000.toInt()
        val px=(x-.5).coerceIn(0.0,w-1.0); val py=(y-.5).coerceIn(0.0,h-1.0)
        val l=px.toInt(); val t=py.toInt(); val r=min(l+1,w-1); val b=min(t+1,h-1)
        val dx=px-l; val dy=py-t
        var out=0xff000000.toInt()
        for (shift in 0..16 step 8) {
            fun ch(i:Int) = (rgb[i] ushr shift) and 255
            val top=ch(t*w+l)*(1-dx)+ch(t*w+r)*dx
            val bottom=ch(b*w+l)*(1-dx)+ch(b*w+r)*dx
            out=out or ((top*(1-dy)+bottom*dy).roundToInt() shl shift)
        }
        return out
    }
}

/** Inverse display warp, then rotation about the centre of the outer ROI. */
internal class RowPose private constructor(val angle: Int, private val warp: Perspective?) {
    constructor(angle:Int):this(angle,null)
    val kind get() = if (warp!=null) "perspective" else if(angle==0) "identity" else "rotation"

    /** Select projective correction only for two independently agreeing top/bottom edge fits. */
    fun refine(first:DigitRow.Hit,verified:DigitRow.Hit):RowPose {
        fun edges(hit:DigitRow.Hit): Pair<Double,Double>? {
            val (a,m,b)=hit.digits
            val h=(a.h+b.h)*.5
            if(h<24 || hit.digits.any { it.w<it.h*.42 }) return null
            fun cx(c:DigitRow.Box) = (c.l+c.r)*.5
            val span=cx(b)-cx(a)
            val f=(cx(m)-cx(a))/span
            if(abs(m.t-(a.t+(b.t-a.t)*f))>h*.10 || abs(m.b-(a.b+(b.b-a.b)*f))>h*.10) return null
            val top=(b.t-a.t)/span; val bottom=(b.b-a.b)/span
            return (top to bottom).takeIf { abs(top-bottom) in 0.08..0.28 && abs(top)<.23 && abs(bottom)<.23 }
        }
        val (top,bottom)=edges(first) ?: return this
        val (t2,b2)=edges(verified) ?: return this
        if(abs(top-t2)>.035 || abs(bottom-b2)>.035) return this
        val a=first.digits.first(); val box=first.box; val cx=(a.l+a.r)*.5
        val tl=a.t+top*(box.l-cx)-1; val tr=a.t+top*(box.r-cx)-1
        val bl=a.b+bottom*(box.l-cx)+1; val br=a.b+bottom*(box.r-cx)+1
        val left=bl-tl; val right=br-tr
        if(min(left,right)<box.h*.66 || max(left,right)>box.h*1.20) return this
        return RowPose(angle,Perspective(box,tl,tr,bl,br))
    }

    private class Perspective(val box:DigitRow.Box,val tl:Double,val tr:Double,val bl:Double,val br:Double) {
        private val g=(bl-tl)/(br-tr)-1
        fun point(x:Double,y:Double):Pair<Double,Double> {
            val u=(x-box.l)/box.w; val v=(y-box.t)/box.h
            val z=1+g*u
            if(z<.3) return -1.0 to -1.0
            return (box.l+u*(1+g)*box.w/z) to ((tl+u*((1+g)*tr-tl)+v*(bl-tl))/z)
        }
    }
    private val c=cos(angle*PI/180); private val s=sin(angle*PI/180)
    fun x(x: Double,y: Double,w:Int,h:Int) = c*(x-w*.5)-s*(y-h*.5)+w*.5
    fun y(x: Double,y: Double,w:Int,h:Int) = s*(x-w*.5)+c*(y-h*.5)+h*.5
    fun rectify(p: ScreenPixels): ScreenPixels = if(angle==0 && warp==null) p else ScreenPixels(p.w,p.h,IntArray(p.w*p.h) { i ->
        val u=i%p.w+.5; val v=i/p.w+.5
        val (rx,ry)=warp?.point(u,v) ?: (u to v)
        p.color(x(rx,ry,p.w,p.h),y(rx,ry,p.w,p.h))
    })
    fun quad(box: DigitRow.Box,p:ScreenPixels) = listOf(box.l to box.t,box.r to box.t,box.r to box.b,box.l to box.b).map { (a,b) ->
        val (u,v)=warp?.point(a.toDouble(),b.toDouble()) ?: (a.toDouble() to b.toDouble())
        x(u,v,p.w,p.h)/p.w to y(u,v,p.w,p.h)/p.h
    }

    data class Fit(val pose:RowPose,val image:ScreenPixels,val hit:DigitRow.Hit)
    fun relativeHit(hit:DigitRow.Hit,box:DigitRow.Box): DigitRow.Hit {
        fun shift(b:DigitRow.Box) = DigitRow.Box(b.l-box.l,b.t-box.t,b.r-box.l,b.b-box.t)
        return hit.copy(box=shift(hit.box),digits=hit.digits.map(::shift))
    }
    fun cropHit(crop:ScreenPixels, hit:DigitRow.Hit, box:DigitRow.Box):DigitRow.Hit {
        val expected=relativeHit(hit,box)
        return crop.locate()?.takeIf { DigitRow.consistent(expected.box,it.box) &&
            it.digits.zip(expected.digits).all { (a,b) -> abs(a.r-b.r)<=max(2.0,expected.box.h*.12) }
        } ?: expected
    }
    // Compare the fitted edges in unwarped ROI coordinates. Right edges are
    // stable even when a full-width digit changes to a narrow seven-segment 1.
    private fun agrees(a: DigitRow.Hit,b: DigitRow.Hit,p: ScreenPixels): Boolean {
        if (!DigitRow.consistent(a.box,b.box)) return false
        val tolerance=max(2.0,max(a.box.h,b.box.h)*.16)
        return quad(a.box,p).zip(quad(b.box,p)).all { (u,v) ->
            hypot((u.first-v.first)*p.w,(u.second-v.second)*p.h)<=tolerance*1.4
        } && a.digits.zip(b.digits).all { (u,v) ->
            abs(u.r-v.r)<=tolerance && abs(u.t-v.t)<=tolerance && abs(u.b-v.b)<=tolerance
        }
    }

    data class Lock(val pose:RowPose,val box:DigitRow.Box,val anchor:DigitRow.Hit) {
        fun observe(straight:ScreenPixels):DigitRow.Hit? {
            val margin=max(2,box.h/5)
            val window=DigitRow.Box(max(0,box.l-margin),max(0,box.t-margin),
                min(straight.w,box.r+margin),min(straight.h,box.b+margin))
            val local=straight.crop(window).locate()
            fun global(b:DigitRow.Box)=DigitRow.Box(b.l+window.l,b.t+window.t,b.r+window.l,b.b+window.t)
            val hit=local?.let { it.copy(box=global(it.box),digits=it.digits.map(::global)) }
            // Brightness and the displayed value change the thresholded glyph
            // extents. Keep the cached crop fixed, but tolerate small changes
            // in the measured ink as long as all three slots have margins.
            fun fits(row:DigitRow.Hit):Boolean = containsStrokes(box,row) &&
                row.digits.zip(anchor.digits).all { (seen,expected) ->
                    val tolerance=max(2.0,expected.h*.24)
                    abs(seen.r-expected.r)<=tolerance && abs(seen.t-expected.t)<=tolerance &&
                        abs(seen.b-expected.b)<=tolerance
                }
            return hit?.takeIf(::fits) ?: straight.locate()?.takeIf(::fits)
        }
    }

    private fun lockFrom(a:DigitRow.Hit,b:DigitRow.Hit,p:ScreenPixels):Lock? {
        if (!agrees(a,b,p)) return null
        val margin=max(1,max(a.box.h,b.box.h)/10)
        val union=DigitRow.Box(min(a.box.l,b.box.l),min(a.box.t,b.box.t),max(a.box.r,b.box.r),max(a.box.b,b.box.b))
        for (pad in margin downTo 0) {
            val box=DigitRow.Box(union.l-pad,union.t-pad,union.r+pad,union.b+pad)
            if(box.l<0 || box.t<0 || box.r>p.w || box.b>p.h) continue
            if(quad(box,p).any { (x,y)-> x !in 0.0..1.0 || y !in 0.0..1.0 }) continue
            if(containsStrokes(box,a) && containsStrokes(box,b)) return Lock(this,box,a)
        }
        return null
    }

    companion object {
        private val probeAngles=listOf(0,-8,8,-16,16,-24,24,-32,32)
        val angles=listOf(0,-8,8,-16,16,-20,20,-12,12,-24,24,-4,4,-32,32)

        private fun containsStrokes(box:DigitRow.Box,hit:DigitRow.Hit): Boolean =
            hit.digits.size==3 && hit.digits.all { it.l>box.l && it.t>box.t && it.r<box.r && it.b<box.b }

        /** Each angle must explain three visible glyphs in two distinct input frames. */
        fun confirm(images:List<ScreenPixels>, order:List<Int> = angles, withinBudget:()->Boolean = { true }):Lock? {
            var best:Lock?=null
            var quality=Double.NEGATIVE_INFINITY
            for(angle in order) {
                if(!withinBudget()) break
                val pose=RowPose(angle)
                val observations=mutableListOf<Pair<ScreenPixels,DigitRow.Hit>>()
                for(source in images) {
                    if(!withinBudget()) break
                    val p=pose.rectify(source)
                    val hit=p.locate() ?: continue
                    for((prev,a) in observations) {
                        val base=pose.lockFrom(a,hit,p) ?: continue
                        // Prefer fits that straighten the entire row, rather than angle choices
                        // that happen to align three bright fragments or a nearby legend.
                        fun spread(x:DigitRow.Hit) = (x.digits.maxOf { it.t }-x.digits.minOf { it.t }+
                            x.digits.maxOf { it.b }-x.digits.minOf { it.b }).toDouble()/x.box.h
                        val score=(a.score+hit.score)/2 - (spread(a)+spread(hit))*.46-abs(angle)*.001
                        if(score<=quality) continue
                        val refined=pose.refine(a,hit)
                        val improved=if(refined!==pose && withinBudget()) {
                            val first=refined.rectify(prev)
                            val second=refined.rectify(source)
                            val u=first.locate(); val v=second.locate()
                            if(u!=null && v!=null && DigitRow.consistent(a.box,u.box)) refined.lockFrom(u,v,first) else null
                        } else null
                        best=improved ?: base
                        quality=score
                    }
                    observations.add(source to hit)
                }
            }
            return best
        }

        fun locate(p:ScreenPixels, withinBudget: () -> Boolean = { true }): Fit? {
            var best:Fit?=null
            var bestScore=Double.NEGATIVE_INFINITY
            for (angle in probeAngles) {
                if (!withinBudget()) break
                val pose=RowPose(angle)
                val image=pose.rectify(p)
                val hit=image.locate() ?: continue
                if (pose.quad(hit.box,p).any { (x,y)-> x !in 0.0..1.0 || y !in 0.0..1.0 }) continue
                if(angle==0) {
                    val crop=image.crop(hit.box)
                    val local=pose.cropHit(crop,hit,hit.box)
                    if(DigitRow.decodeSegments(crop.w,crop.h,crop.rgb,local)!=null) return Fit(pose,image,hit)
                }
                val score=hit.score-abs(angle)*.001
                if (score>bestScore) { best=Fit(pose,image,hit); bestScore=score }
            }
            return best
        }
    }
}
