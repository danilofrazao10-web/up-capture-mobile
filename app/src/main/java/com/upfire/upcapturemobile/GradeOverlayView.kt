package com.upfire.upcapturemobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Grade de enquadramento (regra dos terços) desenhada por cima do preview
 * da câmera, igual à "framing grid" do NDI Toolkit.
 */
class GradeOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val tinta = Paint().apply {
        color = Color.argb(140, 255, 255, 255)
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val larguraTerco = width / 3f
        val alturaTerco = height / 3f
        canvas.drawLine(larguraTerco, 0f, larguraTerco, height.toFloat(), tinta)
        canvas.drawLine(larguraTerco * 2, 0f, larguraTerco * 2, height.toFloat(), tinta)
        canvas.drawLine(0f, alturaTerco, width.toFloat(), alturaTerco, tinta)
        canvas.drawLine(0f, alturaTerco * 2, width.toFloat(), alturaTerco * 2, tinta)
    }
}
