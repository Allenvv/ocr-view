package com.lab.pm25_capture

import kotlin.math.*

/** Locator for bright white/blue segmented displays. It never predicts a digit. */
internal object LedRow {
    // Search near-level hypotheses densely, then larger in-plane tilts within budget.
    val angles=listOf(0,-8,8,-12,12,-16,16,-4,4)+(20..56 step 4).flatMap { listOf(-it,it) }
    data class Mask(val points:IntArray, val strength:IntArray)

    fun mask(p:ScreenPixels):Mask? {
        val (w,h)=p
        if(min(w,h)<14) return null
        val signal=IntArray(w*h) { i ->
            val c=p.rgb[i]
            val r=c shr 16 and 255; val g=c shr 8 and 255; val b=c and 255
            min(g,b)+((b-r).coerceIn(0,90))/2-max(0,r-b)/2
        }
        val sum=IntArray((w+1)*(h+1)); val stride=w+1
        for(y in 0 until h) for(x in 0 until w) {
            val i=(y+1)*stride+x+1
            sum[i]=signal[y*w+x]+sum[i-1]+sum[i-stride]-sum[i-stride-1]
        }
        val radius=(min(w,h)/9).coerceIn(3,10)
        val scores=IntArray(w*h) { i ->
            val x=i%w; val y=i/w
            val l=max(0,x-radius); val t=max(0,y-radius); val r=min(w,x+radius+1); val b=min(h,y+radius+1)
            val mean=(sum[b*stride+r]-sum[b*stride+l]-sum[t*stride+r]+sum[t*stride+l])/((r-l)*(b-t))
            if(signal[i]<105) 0 else max(0,signal[i]-mean)
        }
        val hist=IntArray(301)
        scores.forEach { hist[it.coerceAtMost(300)]++ }
        var tail=0
        val peak=(300 downTo 1).firstOrNull { tail+=hist[it]; tail>=max(5,w*h/180) } ?: return null
        if(peak<35) return null
        val gate=max(24,(peak*.30).roundToInt())
        val points=scores.indices.filter { scores[it]>=gate }.toIntArray()
        return Mask(points,scores)
    }

    /** Suppress the faint, unlit segments of a white LED using the crop alone. */
    fun recRaster(p:ScreenPixels):ScreenPixels {
        val signal=IntArray(p.rgb.size) { i ->
            val c=p.rgb[i]
            (3*(c shr 8 and 255)+2*(c and 255))/5
        }
        val histogram=IntArray(256)
        signal.forEach { histogram[it]++ }
        fun percentile(percent:Int):Int {
            var acc=0
            return histogram.indices.first { acc+=histogram[it]; acc*100>=percent*signal.size }
        }
        val dark=percentile(2); val bright=percentile(99); val top=percentile(88)
        var neutrality=0; var count=0
        for(i in signal.indices) if(signal[i]>=top) {
            val c=p.rgb[i]; val r=c shr 16 and 255; val b=c and 255
            neutrality+=abs(b-r); count++
        }
        if(bright<220 || bright-dark<85 || count==0 || neutrality>count*14) return p
        val cutoff=dark+(bright-dark)*.67
        return ScreenPixels(p.w,p.h,IntArray(signal.size) { i ->
            if(signal[i]>=cutoff) 0xffffffff.toInt() else 0xff000000.toInt()
        })
    }

    private fun spans(n:Int, maxHole:Int, included:(Int)->Boolean):List<IntRange> {
        val out=mutableListOf<IntRange>()
        var start=-1; var end=-1
        for(i in 0 until n) if(included(i)) {
            if(start<0 || i-end>maxHole+1) {
                if(start>=0) out.add(start..end)
                start=i
            }
            end=i
        }
        if(start>=0) out.add(start..end)
        return out
    }

    fun locate(p:ScreenPixels, mask:Mask, angle:Int, expected:List<Pair<Double,Double>>?=null):IntegerRow.Fit? {
        val (w,h)=p
        val inverse=RowPose(-angle); val pose=RowPose(angle)
        // Project ink into expanded row coordinates; never rotate a clipped canvas.
        val pad=max(w,h)/2+2; val cols=w+2*pad; val rows=h+2*pad
        val limits=expected?.map { (x,y) -> inverse.x(x*w,y*h,w,h) to inverse.y(x*w,y*h,w,h) }?.let { q ->
            val t=q.minOf { it.second }; val b=q.maxOf { it.second }; val margin=(b-t)*.20
            doubleArrayOf(q.minOf { it.first }-margin,t-margin,q.maxOf { it.first }+margin,b+margin)
        }
        val us=IntArray(mask.points.size); val vs=IntArray(mask.points.size) { -1 }; val yCount=IntArray(rows)
        for((j,i) in mask.points.withIndex()) {
            val x=i%w+.5; val y=i/w+.5
            val rx=inverse.x(x,y,w,h); val ry=inverse.y(x,y,w,h)
            if(limits!=null && (rx<limits[0] || rx>limits[2] || ry<limits[1] || ry>limits[3])) continue
            val u=floor(rx).toInt()+pad; val v=floor(ry).toInt()+pad
            us[j]=u; vs[j]=v; yCount[v]++
        }
        var best:IntegerRow.Fit?=null
        val peak=yCount.maxOrNull() ?: return null
        if(peak<4) return null
        val bands=listOf(.12,.22,.35).flatMap { fraction ->
            spans(rows,1) { yCount[it]>=max(3,(peak*fraction).roundToInt()) }
        }.distinct()
        for(band in bands) {
            val height=band.last-band.first+1
            if(height !in max(6,(min(w,h)*.15).roundToInt())..(min(w,h)*.78).roundToInt()) continue
            val xCount=IntArray(cols); val top=IntArray(cols){rows}; val bottom=IntArray(cols){-1}
            val power=IntArray(cols); val edge=BooleanArray(cols)
            for(j in vs.indices) if(vs[j] in band) {
                val u=us[j]; val v=vs[j]; val i=mask.points[j]
                xCount[u]++; top[u]=min(top[u],v); bottom[u]=max(bottom[u],v); power[u]+=mask.strength[i]
                if(i%w==0 || i%w==w-1 || i/w==0 || i/w==h-1) edge[u]=true
            }
            data class Glyph(val x:IntRange,val top:Int,val bottom:Int,val power:Int,val count:Int,val edge:Boolean)
            for(hole in 0..1) {
                val glyphs=spans(cols,hole) { xCount[it]>=max(1,(height*.12).roundToInt()) }.map { xs ->
                    Glyph(xs,xs.minOf { top[it] },xs.maxOf { bottom[it] },xs.sumOf { power[it] },xs.sumOf { xCount[it] },xs.any { edge[it] })
                }.filter { it.bottom-it.top+1>=height*.48 && it.count>=max(3,(height*.70).roundToInt()) }
                for(gap in listOf(.43,.58,.71)) {
                    val groups=mutableListOf<MutableList<Glyph>>()
                    for(g in glyphs) {
                        if(groups.isEmpty() || g.x.first-groups.last().last().x.last-1>max(2,(height*gap).roundToInt())) groups.add(mutableListOf())
                        groups.last().add(g)
                    }
                    for(group in groups) {
                        if(group.size!=3 || group.any { it.edge || it.x.last-it.x.first+1>height*.99 }) continue
                        val t=group.minOf { it.top }; val b=group.maxOf { it.bottom }+1; val tall=b-t
                        if(group.any { it.top-t>tall*.34 || b-1-it.bottom>tall*.34 }) continue
                        val left=group.first().x.first-pad; val right=group.last().x.last+1-pad
                        val extra=max(1,(tall*.10).roundToInt())
                        val box=(extra downTo 1).firstNotNullOfOrNull { n ->
                            DigitRow.Box(left-n,t-pad-n,right+n,b-pad+n).takeIf { pose.quad(it,p).all { (x,y) -> x in 0.0..1.0 && y in 0.0..1.0 } }
                        } ?: continue
                        val spread=group.maxOf { it.top }-t+b-1-group.minOf { it.bottom }
                        val avg=group.sumOf { it.power }.toDouble()/group.sumOf { it.count }
                        val d1=group[1].x.last-group[0].x.last; val d2=group[2].x.last-group[1].x.last
                        if(min(d1,d2)<tall*.20 || max(d1,d2)>tall*1.30 || min(d1,d2)<max(d1,d2)*.46) continue
                        val score=group.size*.40+tall.toDouble()/min(w,h)-spread.toDouble()/tall*1.50-abs(d1-d2).toDouble()/(d1+d2)*.42-abs(angle)*.003+avg*.0015
                        if(score>(best?.score ?: Double.NEGATIVE_INFINITY)) best=IntegerRow.Fit(pose,p,box,group.size,score,led=true)
                    }
                }
            }
        }
        return best
    }
}
