package com.rakib.tappilot.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.Gravity
import android.view.View
import android.widget.*
import com.rakib.tappilot.R
import com.rakib.tappilot.Mode
import com.rakib.tappilot.ModeManager
import com.rakib.tappilot.Prefs
import java.util.Locale

/** Native panel with an independently ticking, elapsed-time progress dial. */
internal object CompanionPanel {
    
    fun banner(ctx: Context, title: String, caption: String?, large: Boolean = false): View {
        val p = Ui.p
        fun px(i: Int) = Ui.dp(ctx,i)
        val shell = Ui.row(ctx)
        shell.background = Ui.bg(ctx,p.accBg,24).apply {
            colors = if (p.dark) intArrayOf(0xff30242a.toInt(),0xff503328.toInt()) else intArrayOf(0xfffff3e8.toInt(),0xffffd8b4.toInt())
            orientation = android.graphics.drawable.GradientDrawable.Orientation.TL_BR
        }
        shell.setPadding(px(16),px(10),px(8),px(10))
        val copy = Ui.column(ctx,0,7)
        copy.addView(Ui.text(ctx,title,if (large) 23f else 20f,p.t1,true))
        if (!caption.isNullOrBlank()) copy.addView(Ui.text(ctx,caption,13f,p.t2),Ui.lp(ctx,5))
        shell.addView(copy, LinearLayout.LayoutParams(0,-2,1f))
        val side = px(if (large) 124 else 84)
        shell.addView(PilotMascot(ctx),LinearLayout.LayoutParams(side,side))
        return shell
    }

    fun modeRow(ctx: Context, choice: Mode, selected: Boolean, select: () -> Unit): View {
        val p = Ui.p
        val row = Ui.row(ctx)
        fun px(i: Int) = Ui.dp(ctx,i)
        val (name,desc) = when(choice) {
            Mode.OFF -> "Off" to "No access to your device."
            Mode.VIEW -> "View only" to "AI can see your screen but can’t tap or type."
            Mode.CONTROL -> "Control" to "AI can see, tap and type. Important actions ask first."
        }
        row.background=Ui.bg(ctx,if(selected)p.accBg else p.surf,19,if(selected)p.acc else p.line)
        row.setPadding(px(15),px(12),px(14),px(12))
        val color=if(selected)p.acc else p.t2
        row.addView(object : View(ctx){
            val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply{this.color=color;strokeWidth=1.9f;style=Paint.Style.STROKE;strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND}
            override fun onDraw(c: Canvas) {
                c.scale(width/28f,height/28f)
                when(choice){
                    Mode.OFF -> { c.drawArc(4f,5f,24f,25f,310f,280f,false,pen);c.drawLine(14f,2f,14f,13f,pen) }
                    Mode.VIEW -> { c.drawPath(Path().apply{moveTo(2f,14f);quadTo(14f,-3f,26f,14f);quadTo(14f,31f,2f,14f)},pen);c.drawCircle(14f,14f,3.6f,pen) }
                    Mode.CONTROL -> { c.drawPath(Path().apply{moveTo(5f,2f);lineTo(24f,15f);lineTo(15f,16f);lineTo(10f,24f);close()},pen) }
                }
            }
        },LinearLayout.LayoutParams(px(25),px(25)))
        val text = Ui.column(ctx,12)
        text.addView(Ui.text(ctx,name,16f,p.t1,true))
        text.addView(Ui.text(ctx,desc,13f,p.t2),Ui.lp(ctx,2))
        row.addView(text,LinearLayout.LayoutParams(0,-2,1f))
        val radio=FrameLayout(ctx).apply{background=Ui.bg(ctx,p.surf,16,color)}
        if(selected)radio.addView(View(ctx).apply{background=Ui.bg(ctx,p.acc,12)}, FrameLayout.LayoutParams(px(12),px(12),Gravity.CENTER))
        row.addView(radio,LinearLayout.LayoutParams(px(22),px(22)))
        row.isSelected=selected
        row.isFocusable=true
        row.contentDescription="$name. $desc"
        row.setOnClickListener{if(!selected)select()}
        return row
    }
}

internal class GlassDial(ctx: Context,private val mode: Mode,private val demo: Boolean,private val end: Long):View(ctx){
    private val p=Ui.p
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG)
    private val tick=Runnable{invalidate()}
    override fun onDetachedFromWindow(){removeCallbacks(tick);super.onDetachedFromWindow()}
    override fun onDraw(c:Canvas){
        val remaining=if(demo)(end-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L) else ModeManager.remainingMs()
        val duration=if(demo)900000L else Prefs.autoOffMinutes*60000L
        val active=mode!=Mode.OFF && duration>0
        val sec=(remaining+999)/1000
        val label=if(mode==Mode.OFF)"Off" else if(!active)"On" else String.format(Locale.US,"%02d:%02d",sec/60,sec%60)
        val sub=if(mode==Mode.OFF)"Access paused" else if(active)"remaining" else "No timer"
        contentDescription="$label $sub"
        val size=minOf(width,height).toFloat()
        c.translate(width/2f,height/2f)
        val r=size*.413f
        val arc=if(active)(remaining.toFloat()/duration).coerceIn(0f,1f)*360f else if(mode==Mode.OFF)0f else 360f
        pen.style=Paint.Style.STROKE;pen.strokeCap=Paint.Cap.ROUND
        pen.strokeWidth=size*.09f;pen.color=p.line
        c.drawCircle(0f,0f,r,pen)
        pen.strokeWidth=size*.068f;pen.color=p.surf;c.drawCircle(0f,0f,r,pen)
        if(arc>0){
            pen.shader=LinearGradient(-r,-r,r,r,0xffffbd66.toInt(),0xffed4619.toInt(),Shader.TileMode.CLAMP)
            c.drawArc(-r,-r,r,r,-90f,arc,false,pen)
            pen.shader=null
            pen.strokeWidth=size*.013f;pen.color=0x78ffffff
            c.drawArc(-r,-r,r,r,-90f,arc,false,pen)
            c.save();c.rotate(arc);pen.style=Paint.Style.FILL;pen.color=0xfffff5d6.toInt();c.drawCircle(0f,-r,size*.026f,pen);c.restore()
        }
        pen.style=Paint.Style.FILL;pen.color=p.t1;pen.textAlign=Paint.Align.CENTER
        pen.typeface=Typeface.DEFAULT_BOLD;pen.textSize=size*(if(label.length>5).16f else .19f)
        c.drawText(label,0f,size*.025f,pen)
        pen.typeface=Typeface.DEFAULT;pen.color=p.t2;pen.textSize=size*.079f
        c.drawText(sub,0f,size*.155f,pen)
        removeCallbacks(tick)
        if(active&&remaining>0)postDelayed(tick,1+(remaining-1)%1000)
    }
}
