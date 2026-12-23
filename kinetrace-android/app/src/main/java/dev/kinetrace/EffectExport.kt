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
import java.nio.ByteBuffer

@UnstableApi
internal class EffectExport(private val capture: EffectRecording) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean) = SubjectProgram(capture,useHdr)
}

@UnstableApi
internal class SubjectProgram(private val capture: EffectRecording, hdr: Boolean) : BaseGlShaderProgram(hdr,1) {
    private val fx = SubjectEffects(capture.settings,capture.w,capture.h)
    private val layer = Bitmap.createBitmap(fx.w,fx.h,Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(layer)
    private val texture = GlUtil.createTexture(layer)
    private val snapshot by lazy { Bitmap.createBitmap(fx.w,fx.h,Bitmap.Config.ARGB_8888) }
    private val pixels by lazy { ByteBuffer.allocateDirect(fx.w*fx.h*4) }
    private val viewport = IntArray(4)
    private val shader = GlProgram(VERTEX,FRAGMENT).apply {
        setBufferAttribute("position",GlUtil.getNormalizedCoordinateBounds(),4)
        setSamplerTexIdUniform("layer",texture,1)
    }
    private val mode = when (fx.options.mode) {
        EffectMode.POP -> 1
        EffectMode.LOCK -> 2
        else -> 3
    }

    override fun configure(inputWidth: Int, inputHeight: Int) = Size(inputWidth,inputHeight)

    private fun draw(mode: Int) {
        shader.setIntUniform("mode",mode)
        shader.setFloatUniform("amount",fx.backgroundStrength)
        shader.setFloatsUniform("velocity",floatArrayOf(fx.blurX,-fx.blurY))
        shader.bindAttributesAndUniforms()
        glDrawArrays(GL_TRIANGLE_STRIP,0,4)
        GlUtil.checkGlError()
    }

    // The output framebuffer is still empty. Sample into a small viewport
    // there, then overwrite the whole frame with the final composite.
    private fun sampleEcho(): Bitmap {
        glGetIntegerv(GL_VIEWPORT,viewport,0)
        glViewport(0,0,fx.w,fx.h)
        try {
            draw(0)
            pixels.rewind()
            glReadPixels(0,0,fx.w,fx.h,GL_RGBA,GL_UNSIGNED_BYTE,pixels)
            GlUtil.checkGlError()
            pixels.rewind()
            snapshot.copyPixelsFromBuffer(pixels)
            return snapshot
        } finally { glViewport(viewport[0],viewport[1],viewport[2],viewport[3]) }
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            shader.use()
            shader.setSamplerTexIdUniform("video",inputTexId,0)
            if (capture.advance(presentationTimeUs)) {
                fx.update(capture.stamp,capture.pose,capture.mask,::sampleEcho)
                layer.eraseColor(Color.TRANSPARENT)
                fx.drawLayer(canvas,capture.pose)
                GlUtil.setTexture(texture,layer)
            }
            draw(mode)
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
            uniform int mode;
            uniform float amount;
            uniform vec2 velocity;
            varying vec2 uv;
            void main() {
                vec2 topDown = vec2(uv.x, 1.0 - uv.y);
                if (mode == 0) {
                    gl_FragColor = texture2D(video, topDown);
                    return;
                }
                vec4 fg = texture2D(layer, topDown);
                vec3 rgb = texture2D(video, uv).rgb;
                if (mode == 3) {
                    rgb = fg.rgb + rgb * (1.0 - fg.a);
                } else {
                    vec3 background = vec3(dot(rgb, vec3(0.213, 0.715, 0.072)));
                    if (mode == 2) {
                        background = vec3(0.0);
                        for (int i = 0; i < 7; ++i) {
                            background += texture2D(video, uv + velocity*(float(i)/6.0-0.5)).rgb / 7.0;
                        }
                    }
                    rgb = mix(rgb, background, amount * (1.0 - fg.a));
                }
                gl_FragColor = vec4(rgb,1.0);
            }
        """
    }
}
