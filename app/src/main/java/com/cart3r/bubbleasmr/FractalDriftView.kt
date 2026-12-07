package com.cart3r.bubbleasmr

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.MotionEvent
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.random.Random

/** Full-screen, self-contained GLES3 Mandelbulb scene. No Compose Canvas or bitmap fractal. */
class FractalDriftView(context: Context) : GLSurfaceView(context) {
    private val scene = FractalRenderer()
    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        setRenderer(scene)
        renderMode = RENDERMODE_CONTINUOUSLY
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val x = event.getX(event.actionIndex) / width.coerceAtLeast(1)
                    val y = event.getY(event.actionIndex) / height.coerceAtLeast(1)
                    queueEvent { scene.addSeed(x, y) }
                    true
                }
                else -> true
            }
        }
    }
    override fun onPause() { super.onPause() }
    override fun onResume() { super.onResume() }
    fun setAudioReactive(value: Boolean) { scene.audioReactive = value }
    fun setMood(value: Int) { scene.mood = value.coerceIn(0, 3) }
}

private class FractalRenderer : GLSurfaceView.Renderer {
    @Volatile var audioReactive = true
    @Volatile var mood = 0
    private var program = 0
    private var startNs = 0L
    private var width = 1
    private var height = 1
    private val seeds = ArrayList<Seed>(12)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f,-1f, 1f,-1f, -1f,1f, 1f,1f)); position(0)
    }
    private data class Seed(val x: Float, val y: Float, val born: Float, val kind: Float)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.015f,0.025f,0.055f,1f)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        program = linkProgram(VERTEX, FRAGMENT)
        startNs = System.nanoTime()
    }
    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { width=max(1,w); height=max(1,h); GLES30.glViewport(0,0,width,height) }
    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (program == 0) return
        val t=(System.nanoTime()-startNs)/1_000_000_000f
        val a=if(audioReactive) FractalAudioBus.snapshot() else FractalAudioBus.Snapshot(0f,0f,0f,0f)
        synchronized(seeds) { seeds.removeAll { t-it.born > 8.5f } }
        GLES30.glUseProgram(program)
        quad.position(0)
        val pos=GLES30.glGetAttribLocation(program,"aPosition")
        GLES30.glEnableVertexAttribArray(pos)
        GLES30.glVertexAttribPointer(pos,2,GLES30.GL_FLOAT,false,0,quad)
        uniform1f("uTime",t); uniform2f("uResolution",width.toFloat(),height.toFloat())
        uniform3f("uAudio",a.bass,a.mids,a.highs)
        uniform1f("uMood",mood.toFloat())
        val packed=FloatArray(48)
        for (i in 0 until 12) packed[i*4+2] = -1f
        synchronized(seeds) {
            seeds.forEachIndexed { i,s -> packed[i*4]=s.x; packed[i*4+1]=s.y; packed[i*4+2]=t-s.born; packed[i*4+3]=s.kind }
        }
        GLES30.glUniform4fv(GLES30.glGetUniformLocation(program,"uSeeds[0]"),12,packed,0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP,0,4)
        GLES30.glDisableVertexAttribArray(pos)
    }
    fun addSeed(x:Float,y:Float) { synchronized(seeds) { if(seeds.size>=12) seeds.removeAt(0); seeds.add(Seed(x.coerceIn(0f,1f),y.coerceIn(0f,1f),(System.nanoTime()-startNs)/1e9f,Random.nextFloat())) } }
    private fun uniform1f(n:String,v:Float)=GLES30.glUniform1f(GLES30.glGetUniformLocation(program,n),v)
    private fun uniform2f(n:String,a:Float,b:Float)=GLES30.glUniform2f(GLES30.glGetUniformLocation(program,n),a,b)
    private fun uniform3f(n:String,a:Float,b:Float,c:Float)=GLES30.glUniform3f(GLES30.glGetUniformLocation(program,n),a,b,c)

    private fun compile(type:Int,src:String):Int { val s=GLES30.glCreateShader(type); GLES30.glShaderSource(s,src); GLES30.glCompileShader(s); val ok=IntArray(1); GLES30.glGetShaderiv(s,GLES30.GL_COMPILE_STATUS,ok,0); if(ok[0]==0){ val log=GLES30.glGetShaderInfoLog(s); GLES30.glDeleteShader(s); throw IllegalStateException("Fractal shader compile failed: $log") }; return s }
    private fun linkProgram(v:String,f:String):Int { val vs=compile(GLES30.GL_VERTEX_SHADER,v); val fs=compile(GLES30.GL_FRAGMENT_SHADER,f); val p=GLES30.glCreateProgram(); GLES30.glAttachShader(p,vs); GLES30.glAttachShader(p,fs); GLES30.glLinkProgram(p); val ok=IntArray(1); GLES30.glGetProgramiv(p,GLES30.GL_LINK_STATUS,ok,0); GLES30.glDeleteShader(vs); GLES30.glDeleteShader(fs); if(ok[0]==0) throw IllegalStateException("Fractal program link failed: ${GLES30.glGetProgramInfoLog(p)}"); return p }

    companion object {
        private const val VERTEX = """
            #version 300 es
            in vec2 aPosition;
            out vec2 vUv;
            void main(){ vUv=aPosition*0.5+0.5; gl_Position=vec4(aPosition,0.0,1.0); }
        """
        private const val FRAGMENT = """
            #version 300 es
            precision highp float;
            precision highp int;
            in vec2 vUv; out vec4 fragColor;
            uniform float uTime; uniform vec2 uResolution; uniform vec3 uAudio; uniform float uMood;
            uniform vec4 uSeeds[12];
            const float PI=3.14159265359;
            vec2 rot(vec2 p,float a){float c=cos(a),s=sin(a);return mat2(c,-s,s,c)*p;}
            float bulbDE(vec3 p){
                vec3 z=p; float dr=1.0; float r=0.0;
                float power=8.0+0.20*sin(uTime*0.11)+uAudio.y*0.18;
                for(int i=0;i<9;i++){
                    r=length(z); if(r>3.2) break;
                    float theta=acos(clamp(z.z/max(r,0.00001),-1.0,1.0));
                    float phi=atan(z.y,z.x);
                    dr=pow(max(r,0.00001),power-1.0)*power*dr+1.0;
                    float zr=pow(max(r,0.00001),power);
                    theta*=power; phi*=power;
                    z=zr*vec3(sin(theta)*cos(phi),sin(phi)*sin(theta),cos(theta))+p;
                }
                return 0.5*log(max(r,0.00001))*r/max(dr,0.00001);
            }
            vec3 normalAt(vec3 p){float e=0.0015; return normalize(vec3(bulbDE(p+vec3(e,0,0))-bulbDE(p-vec3(e,0,0)),bulbDE(p+vec3(0,e,0))-bulbDE(p-vec3(0,e,0)),bulbDE(p+vec3(0,0,e))-bulbDE(p-vec3(0,0,e))));}
            vec3 palette(float x){
                vec3 a=uMood<0.5?vec3(0.025,0.10,0.19):(uMood<1.5?vec3(0.18,0.10,0.20):(uMood<2.5?vec3(0.24,0.20,0.28):vec3(0.025,0.17,0.12));
                vec3 b=uMood<0.5?vec3(0.08,0.72,0.76):(uMood<1.5?vec3(0.88,0.63,0.34):(uMood<2.5?vec3(0.55,0.76,0.88):vec3(0.28,0.76,0.48));
                vec3 c=uMood<0.5?vec3(0.55,0.32,0.90):(uMood<1.5?vec3(0.74,0.53,0.78):(uMood<2.5?vec3(0.92,0.66,0.78):vec3(0.10,0.48,0.42));
                return a+b*(0.5+0.5*cos(6.28318*(x+vec3(0.0,0.18,0.34))))+c*0.22;
            }
            void main(){
                vec2 uv=(vUv-0.5)*vec2(uResolution.x/uResolution.y,1.0);
                float t=uTime; float breath=1.0+0.035*sin(t*0.42)+uAudio.x*0.055;
                vec3 ro=vec3(0.0,0.0,4.4/breath); vec3 rd=normalize(vec3(uv*1.30,-1.8));
                float spin=t*0.075+uAudio.y*0.035; ro.xz=rot(ro.xz,spin); rd.xz=rot(rd.xz,spin);
                float travel=0.0; float d=0.0; bool hit=false; vec3 p;
                for(int i=0;i<112;i++){p=ro+rd*travel; d=bulbDE(p); if(d<0.0012){hit=true;break;} travel+=max(d*0.72,0.001); if(travel>9.0)break;}
                vec3 col=vec3(0.008,0.015,0.035);
                float neb=0.5+0.5*sin(uv.x*5.0+sin(uv.y*4.0+t*0.035))*cos(uv.y*6.0-t*0.025);
                col+=vec3(0.018,0.035,0.075)*pow(neb,3.0);
                if(hit){
                    vec3 n=normalAt(p); vec3 light=normalize(vec3(-0.55,0.72,0.65));
                    float diff=max(dot(n,light),0.0); float rim=pow(1.0-max(dot(n,-rd),0.0),2.4);
                    float ao=clamp(1.0-travel*0.045,0.35,1.0);
                    float detail=0.5+0.5*sin(17.0*p.x+11.0*p.y+8.0*p.z+sin(t*0.17));
                    col=palette(detail+length(p)*0.12)* (0.20+0.76*diff)*ao;
                    col+=palette(detail+0.3)*rim*(0.42+uAudio.z*0.45);
                    col+=vec3(0.20,0.42,0.62)*pow(max(dot(reflect(-light,n),-rd),0.0),18.0)*0.35;
                }
                // Touch-born mathematical seeds grow, arc inward, and dissolve into the core.
                for(int i=0;i<12;i++){
                    vec4 s=uSeeds[i]; if(s.z<0.0||s.z>8.5)continue;
                    float age=s.z; vec2 q=vUv-s.xy; float drift=age*0.045;
                    q.x+=sin(age*1.3+s.w*6.28)*drift; q.y+=cos(age*1.1+s.w*4.0)*drift*0.6;
                    float radius=0.012+0.030*smoothstep(0.0,1.1,age);
                    float angle=atan(q.y,q.x); float pattern=abs(sin(angle*(5.0+s.w*7.0)+length(q)*180.0-age*2.2));
                    float seed=exp(-length(q)*length(q)/(radius*radius))*(1.0-smoothstep(0.2,0.92,pattern));
                    float fade=1.0-smoothstep(5.8,8.5,age);
                    col+=palette(s.w+age*0.035)*seed*fade*(0.55+uAudio.z*0.35);
                    float halo=exp(-length(q)*65.0)*0.10*fade; col+=vec3(0.15,0.55,0.72)*halo;
                }
                float vignette=1.0-smoothstep(0.35,0.95,length(uv));
                col*=0.62+0.38*vignette;
                col+=vec3(0.035,0.07,0.12)*uAudio.z*0.12;
                col=pow(max(col,vec3(0.0)),vec3(0.88));
                fragColor=vec4(col,1.0);
            }
        """
    }
}
