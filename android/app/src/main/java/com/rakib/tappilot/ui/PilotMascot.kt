package com.rakib.tappilot.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import com.rakib.tappilot.R
import kotlin.math.*

/** All banners share the texture and animation clock, including after a dashboard refresh. */
internal class PilotMascot(context: Context) : View(context) {
    private companion object {
        var texture: Bitmap? = null
        val start = SystemClock.uptimeMillis()
        const val period = 10400L
    }
    private val robot = texture ?: BitmapFactory.decodeResource(resources, R.drawable.pilot_friend,
        BitmapFactory.Options().apply { inSampleSize = 2; inScaled = false }).also { texture = it }
    private val target = RectF(0f, 0f, 360f, 360f)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val arm = Path().apply {
        moveTo(15f,151f); lineTo(78f,151f); lineTo(106f,193f)
        lineTo(137f,210f); lineTo(115f,251f); lineTo(20f,251f); close()
    }
    private val visor = Path().apply {
        moveTo(109f,142f)
        cubicTo(109f,104f,125f,91f,177f,91f)
        cubicTo(229f,91f,249f,100f,249f,141f)
        cubicTo(249f,179f,234f,185f,214f,185f)
        lineTo(145f,185f)
        cubicTo(120f,185f,109f,176f,109f,142f)
        close()
    }
    private val glass = RadialGradient(136f,89f,99f,
        intArrayOf(0xff625650.toInt(),0xff302724.toInt(),0xff17110f.toInt(),0xff22170f.toInt()),
        floatArrayOf(0f,.34f,.72f,1f),Shader.TileMode.CLAMP)
    private val shadow = RadialGradient(0f,0f,1f,0x452f1306,0x002f1306,Shader.TileMode.CLAMP)
    private val face = Path()
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader=RadialGradient(0f,0f,34f,0x95ff8300.toInt(),0x00ff7300,Shader.TileMode.CLAMP)
    }
    private var active=false
    override fun onVisibilityAggregated(isVisible:Boolean) {
        super.onVisibilityAggregated(isVisible)
        active=isVisible
        if(active) invalidate()
    }
    private fun ease(x:Float):Float = x.coerceIn(0f,1f).let { it*it*(3f-2f*it) }
    private fun pulse(t:Float, from:Float, to:Float, edge:Float) =
        ease((t-from)/edge)*ease((to-t)/edge)
    private fun light(c:Canvas, size:Float) {
        ink.style=Paint.Style.STROKE
        ink.color=0x45ff7600; ink.strokeWidth=size+11f; c.drawPath(face,ink)
        ink.color=0xaaff9a16.toInt(); ink.strokeWidth=size+4f; c.drawPath(face,ink)
        ink.color=0xffffed9d.toInt(); ink.strokeWidth=size; c.drawPath(face,ink)
    }
    private fun eye(c:Canvas,x:Float,joy:Float,blink:Float) {
        c.save()
        c.translate(x,139f)
        c.drawCircle(0f,0f,34f,halo)
        val open=(1f-blink)*(1f-joy)
        val w=14f*joy+9f*blink
        face.rewind()
        face.moveTo(-w,10f*open+5f*joy)
        face.quadTo(0f,-26f*joy+1.5f*blink,w+.04f,-10f*open+5f*joy)
        light(c,10f-4f*blink)
        c.restore()
    }
    override fun onDraw(c:Canvas) {
        val moving=ValueAnimator.areAnimatorsEnabled()
        val t=if(moving) ((SystemClock.uptimeMillis()-start)%period)/1000f else 0f
        val phase=t*(2f*PI.toFloat()/10.4f)
        val greet=pulse(t,.18f,2.94f,.62f)
        val joy=max(pulse(t,0f,3.2f,.52f),pulse(t,5.6f,7.65f,.52f))
        val blink=max(pulse(t,4.16f,4.44f,.13f),pulse(t,8.91f,9.18f,.12f))
        val lift=sin(phase*2f)
        val scale=min(width,height)/372f
        c.save()
        c.translate(width*.5f-173f*scale,height*.5f-180f*scale)
        c.scale(scale,scale)
        c.save()
        c.translate(170f,348f); c.scale(97f-6f*lift,11f)
        ink.style=Paint.Style.FILL; ink.color=Color.WHITE; ink.shader=shadow
        c.drawCircle(0f,0f,1f,ink)
        ink.shader=null
        c.restore()
        c.translate(0f,-4.5f*lift)
        c.rotate(-3.6f*greet+1.15f*sin(phase),173f,235f)
        c.save()
        c.clipOutPath(arm)
        c.drawBitmap(robot,null,target,bitmapPaint)
        c.restore()
        // Rounded shoulder stays seated while the forearm swings.
        ink.color=0xfff4761a.toInt()
        c.drawOval(114f,211f,136f,247f,ink)
        c.save()
        c.rotate(greet*(15f+12f*sin(phase*10f)),126f,229f)
        c.clipPath(arm)
        c.drawBitmap(robot,null,target,bitmapPaint)
        c.restore()
        c.save()
        c.rotate(5.8f,179f,138f)
        ink.color=Color.WHITE;ink.shader=glass
        c.drawPath(visor,ink);ink.shader=null
        c.translate(3.2f*sin(phase*2f),-1.6f*greet)
        eye(c,146f,joy,blink);eye(c,211f,joy,blink)
        val smile=joy*7f
        face.rewind()
        face.moveTo(172f-smile,159f)
        face.quadTo(179f,165f+smile,186f+smile,159f)
        light(c,4.5f)
        c.restore()
        c.restore()
        if(active && moving) postInvalidateOnAnimation()
    }
}
