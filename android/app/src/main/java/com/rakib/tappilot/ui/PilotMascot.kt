package com.rakib.tappilot.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import kotlin.math.*

/** Articulated preview mascot. All motion uses a shared clock across UI refreshes. */
internal class PilotMascot(context:Context): View(context) {
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG)
    private val ivory=intArrayOf(0xfffffef7.toInt(),0xffffe8cd.toInt(),0xffd18c5f.toInt())
    private val orange=intArrayOf(0xffffcf6a.toInt(),0xffff761a.toInt(),0xffc53609.toInt())
    private val visor=intArrayOf(0xff514043.toInt(),0xff25191c.toInt(),0xff120f12.toInt())
    private val path=Path()
    private val lights=0xffffdc84.toInt()
    private var visible=false
    private val layers=mutableMapOf<String,Shader>()
    override fun onVisibilityAggregated(isVisible:Boolean){
        super.onVisibilityAggregated(isVisible)
        visible=isVisible
        if(isVisible)invalidate()
    }
    private fun shell(id:String,x:Float,y:Float,w:Float,h:Float,r:Float,palette:IntArray){
        pen.style=Paint.Style.FILL
        pen.alpha=255;pen.shader=layers.getOrPut(id){RadialGradient(x+w*.32f,y+h*.17f,max(w,h)*.88f,palette,null,Shader.TileMode.CLAMP)}
        drawCanvas!!.drawRoundRect(x,y,x+w,y+h,r,r,pen)
        pen.shader=null
    }
    private var drawCanvas:Canvas?=null
    private fun curve(c:Canvas,x:Float,y:Float,cx:Float,cy:Float,x2:Float,y2:Float,w:Float,color:Int){
        path.rewind();path.moveTo(x,y);path.quadTo(cx,cy,x2,y2)
        pen.style=Paint.Style.STROKE;pen.strokeWidth=w;pen.strokeCap=Paint.Cap.ROUND;pen.color=color
        c.drawPath(path,pen)
    }
    private fun ramp(x:Float)=x.coerceIn(0f,1f).let{it*it*(3-2*it)}
    override fun onDraw(c:Canvas){
        val moves=ValueAnimator.areAnimatorsEnabled()
        val now=SystemClock.uptimeMillis()
        val t=if(moves)((now-origin)%8200)/1000f else 1.1f
        val hello=ramp(t/.52f)*ramp((2.8f-t)/.6f)
        val smile=max(hello,ramp((t-4.8f)/.48f)*ramp((6.75f-t)/.55f))
        val blink=max(ramp(1-abs(t-3.6f)/.16f),ramp(1-abs(t-7.5f)/.16f))
        val breath=sin(t*3.065f)
        c.save()
        val scale=min(width,height)/160f
        c.translate((width-160*scale)/2,(height-160*scale)/2);c.scale(scale,scale)
        drawCanvas=c
        pen.style=Paint.Style.FILL;pen.color=0x18000000;c.drawOval(42f,146f,132f,154f,pen)
        c.translate(0f,breath*1.35f)
        shell("l",56f,129f,28f,20f,10f,ivory);shell("r",91f,129f,28f,20f,10f,ivory)
        c.save();c.rotate(42f*hello+hello*16f*sin(t*10f),61f,103f)
        shell("arm",22f,94f,47f,23f,13f,ivory);shell("palm",9f,92f,25f,26f,13f,orange)
        c.restore()
        c.save();c.rotate(-29f,119f,106f)
        shell("right",110f,95f,20f,35f,11f,ivory);shell("hand",109f,117f,22f,19f,11f,orange);c.restore()
        shell("torso",54f,84f,65f,52f,24f,ivory)
        pen.color=0xffee5421.toInt();path.rewind();path.moveTo(80f,104f);path.lineTo(96f,115f);path.lineTo(89f,116f);path.lineTo(85f,123f);path.close();c.drawPath(path,pen)
        c.save();c.rotate(5f*hello+2*breath,88f,75f)
        curve(c,89f,30f,90f,21f,97f,14f,6f,orange[1])
        shell("led",89f,5f,16f,16f,8f,orange)
        shell("ear",35f,48f,108f,32f,15f,orange)
        shell("head",40f,22f,98f,77f,34f,ivory)
        shell("glass",49f,35f,80f,53f,24f,visor)
        curve(c,63f,45f,69f,40f,86f,40f,2f,0x44ffffff)
        for(x in floatArrayOf(71f,107f)){
            val d=6f*(1-blink)*(1-smile)
            for(w in floatArrayOf(10f,5f))curve(c,x-6*smile,60f-d,x,60f-16*smile,x+6*smile+.1f,60f+d,w,if(w>6)0x33ff9725 else lights)
        }
        curve(c,85f-4*smile,72f,89f,74f+8*smile,93f+4*smile,72f,3f,lights)
        c.restore()
        if(hello>.12f){
            pen.style=Paint.Style.FILL;pen.color=Color.argb((255*hello).toInt(),232,89,33)
            pen.textSize=14f;pen.typeface=Typeface.DEFAULT_BOLD;c.drawText("Hi!",5f,38f,pen)
        }
        c.restore();drawCanvas=null
        if(visible&&moves)postInvalidateDelayed(33)
    }
    companion object {private val origin=SystemClock.uptimeMillis()}
}
