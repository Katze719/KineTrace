package dev.kinetrace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.opengl.GLES20.*
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect

@UnstableApi
internal class EffectExport(private val capture: EffectRecording) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean) = subjectProgram(capture,useHdr)
}

@UnstableApi
internal fun subjectProgram(capture: EffectRecording, hdr: Boolean): BaseGlShaderProgram =
    if (capture.settings.mode == EffectMode.TRAILS) TrailProgram(capture,hdr)
    else SubjectProgram(capture,hdr)

@UnstableApi
private class SubjectProgram(private val capture: EffectRecording, hdr: Boolean) : BaseGlShaderProgram(hdr,1) {
    private val renderer = Composite(false,capture.w,capture.h)

    override fun configure(inputWidth: Int, inputHeight: Int) = Size(inputWidth,inputHeight)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            trace("GL export") {
                val changed = capture.advance(presentationTimeUs)
                renderer.draw(inputTexId,capture.stamp,capture.pose,capture.mask,capture.settings,changed,
                    maskChanged = capture.maskChanged)
            }
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e,presentationTimeUs)
        }
    }

    override fun release() {
        try { renderer.close() } finally { super.release() }
    }
}

@UnstableApi
private class TrailProgram(private val capture: EffectRecording, hdr: Boolean) : BaseGlShaderProgram(hdr,1) {
    private val fx = SubjectEffects(capture.settings,capture.w,capture.h)
    private val layer = Bitmap.createBitmap(fx.w,fx.h,Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(layer)
    private val texture = GlUtil.createTexture(layer)
    private val shader = GlProgram(VERTEX,FRAGMENT).apply {
        setBufferAttribute("position",GlUtil.getNormalizedCoordinateBounds(),4)
        setSamplerTexIdUniform("layer",texture,1)
    }
    override fun configure(inputWidth: Int, inputHeight: Int) = Size(inputWidth,inputHeight)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            shader.use()
            shader.setSamplerTexIdUniform("video",inputTexId,0)
            if (capture.advance(presentationTimeUs)) {
                fx.update(capture.stamp,capture.pose,null) { null }
                layer.eraseColor(Color.TRANSPARENT)
                fx.drawLayer(canvas,capture.pose)
                GlUtil.setTexture(texture,layer)
            }
            shader.bindAttributesAndUniforms()
            glDrawArrays(GL_TRIANGLE_STRIP,0,4)
            GlUtil.checkGlError()
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e,presentationTimeUs)
        }
    }

    override fun release() {
        try {
            shader.delete()
            GlUtil.deleteTexture(texture)
        } finally { super.release() }
    }

    companion object {
        private const val VERTEX = """
            attribute vec4 position;
            varying vec2 uv;
            void main() {
                gl_Position = position;
                uv = position.xy * 0.5 + 0.5;
            }
        """
        private const val FRAGMENT = """
            precision highp float;
            uniform sampler2D video;
            uniform sampler2D layer;
            varying vec2 uv;
            void main() {
                vec4 fg = texture2D(layer, vec2(uv.x,1.0-uv.y));
                vec3 rgb = texture2D(video,uv).rgb;
                gl_FragColor = vec4(fg.rgb + rgb * (1.0 - fg.a),1.0);
            }
        """
    }
}
