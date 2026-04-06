package com.manas.manasmb.towerstax;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.*;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import java.util.*;

public class GameView extends SurfaceView implements SurfaceHolder.Callback, Runnable {

    // ── Block types ───────────────────────────────────────────────────────
    private static final int T_STANDARD=0, T_HEAVY=1, T_FRAGILE=2, T_STICKY=3, T_GOLDEN=4;

    private static final int[][] TYPE_COL = {
        {0xFF9E8B78,0xFF7A6B5C}, {0xFF546E7A,0xFF37474F},
        {0xFF1B6CA8,0xFF134E80}, {0xFF8D4E3A,0xFF6D3A2B},
        {0xFFB8860B,0xFF8B6508}
    };
    private static final int[]    TYPE_WIN = {0xFFFFE082,0xFFB0BEC5,0xFFB3E5FC,0xFFFFCC80,0xFFFFFDE7};
    private static final float[]  TYPE_W   = {1.2f,1.05f,1.35f,1.1f,1.25f};
    private static final float[]  TYPE_IM  = {1.0f,0.45f,2.0f,0.25f,0.05f};
    private static final String[] TYPE_LBL = {"Apartment","Concrete","Glass Tower","Brick Apt","Penthouse"};
    private static final String[] TYPE_ICO = {null,"🏗","🪟","🧱","👑"};

    // Background city silhouette — {rx%, rw%, rh%}
    private static final int[][] BGBLDG = {
        {1,10,34},{13,7,25},{22,11,42},{35,8,30},
        {45,12,50},{59,7,28},{68,10,38},{80,8,33},{90,10,45}
    };

    // ── Physics & layout constants ────────────────────────────────────────
    private static final float GRAVITY       = 0.44f;
    private static final int   MAX_INST      = 100;
    private static final float CAM_START     = 0.62f;
    private static final float CR_MIN        = 0.14f, CR_MAX = 0.86f;

    // ── Unified tilt / wobble constants ───────────────────────────────────
    // Tilt is purely visual; kept small so world-space physics and screen visuals stay aligned.
    private static final float MAX_TILT_DEG   =  4f;   // max lean — large enough to feel it, small enough not to mislead placement
    private static final float MAX_WOBBLE_DEG =  2f;   // max sinusoidal wobble on top of lean
    private static final float WOBBLE_DEADZONE= 0.20f; // |normOff| below this → no wobble (stable tower)
    private static final float TILT_SMOOTH    = 0.06f; // slower lerp — no sudden jumps
    private static final float WOBBLE_SPEED   = 0.045f;// phase increment per frame (~2.7 rad/s)
    private static final float PERFECT_TOL_DP = 8f;    // dp: scaled to px in resize()
    // Minimum fraction of the falling block that must overlap the top block to count as a hit.
    // Below this the block falls off — even if one pixel clips the edge.
    private static final float MIN_OVERLAP_RATIO = 0.20f;

    // ── Scaled dimensions (set in resize()) ──────────────────────────────
    private int W, H;
    private float sc;             // H / 900
    private float BLK;            // block height px
    private float CRANE_Y;        // crane rail y px
    private float SPAWN_Y;        // block hang y px (CRANE_Y + cable)
    private float G;              // gravity px/frame²
    private float PERFECT_TOL;    // perfect-snap threshold in px (PERFECT_TOL_DP * sc)

    // ── Thread ───────────────────────────────────────────────────────────
    private Thread thread;
    private volatile boolean running;
    private final SurfaceHolder sfHolder;

    // ── Input flags (written by UI thread, read by game thread) ──────────
    private volatile boolean flagInit, flagDrop, flagToggle, flagStartProtect;

    // ── Game state ────────────────────────────────────────────────────────
    private String phase = "start";
    private final List<Block>           tower    = new ArrayList<>();
    private FallingBlock                falling  = null;
    private final List<CollapsingBlock> collapsing = new ArrayList<>();
    private long collapseStart;
    private int  settleTimer;

    private float craneX, craneVx, craneSpd;
    private int   craneType, nextType;

    private int   score, best;
    private float instability;      // 0–100; derived each frame from COM, never accumulated
    private float camOffset, camTarget;
    private float shakeMag, shakeDur, shakeX, shakeY;
    private boolean darkMode = true;

    // ── Unified physics state ─────────────────────────────────────────────
    private float comX;             // tower centre-of-mass x (world space)
    private float tiltAngle;        // current smoothed lean angle (degrees)
    private float tiltTarget;       // target lean derived from COM
    private float wobblePhase;      // time accumulator for sinusoidal wobble
    private float finalTilt;        // tiltAngle + wobble — single source for rendering AND collision
    private float normOff;          // COM normalised offset [-1,1] vs base half-width
    private boolean debugMode;      // toggleable debug overlay
    private volatile boolean flagDebug;
    private final RectF debugBtn = new RectF();

    private final List<Particle> particles = new ArrayList<>();
    private String flashTxt = "";
    private int    flashCol;
    private float  flashA;

    private final List<Plane> planes = new ArrayList<>();
    private float cloudOff;

    private final RectF modeBtn = new RectF();
    private final SharedPreferences prefs;
    private final Random rng = new Random();

    // ── Reusable paints ───────────────────────────────────────────────────
    private final Paint fp = new Paint(Paint.ANTI_ALIAS_FLAG);  // fill
    private final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);  // text

    // ── Inner data classes ────────────────────────────────────────────────
    // Block stores cx (centre x) as the physics source of truth.
    // x (left edge) is always derived: x = cx - w/2.
    // All overlap / perfect / COM logic must use cx exclusively.
    static class Block {
        float cx;         // centre x — physics reference
        float x;          // left edge = cx - w/2 — drawing convenience only
        float wy, w; int type, seed;
        Block(float cx, float wy, float w, int t, int s) {
            this.cx=cx; this.w=w; this.x=cx-w/2f; this.wy=wy; type=t; seed=s;
        }
    }
    static class FallingBlock extends Block {
        float vy;   // vx intentionally removed — blocks fall straight down
        FallingBlock(float cx, float wy, float w, int t, int s) {
            super(cx, wy, w, t, s);
        }
    }
    static class CollapsingBlock {
        float x,y,w,vx,vy,rot,rotSpd,alpha; int type,seed;
    }
    static class Particle {
        float x,y,vx,vy,alpha,decay,r; int col;
    }
    static class Plane {
        float x,y,dir,spd,sc,delay;
    }

    // ─────────────────────────────────────────────────────────────────────
    public GameView(Context ctx) {
        super(ctx);
        sfHolder = getHolder();
        sfHolder.addCallback(this);
        prefs = ctx.getSharedPreferences("towerstax", Context.MODE_PRIVATE);
        best  = prefs.getInt("best", 0);
        setFocusable(true);
    }

    // ── Surface lifecycle ─────────────────────────────────────────────────
    @Override public void surfaceCreated(SurfaceHolder h)  { resize(); initPlanes(); resume(); }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { resize(); }
    @Override public void surfaceDestroyed(SurfaceHolder h) { pause(); }

    private void resize() {
        W=getWidth(); H=getHeight();
        sc          = H / 900f;
        BLK         = 88 * sc;
        CRANE_Y     = 88 * sc;
        SPAWN_Y     = CRANE_Y + 58 * sc;
        G           = GRAVITY * sc;
        PERFECT_TOL = PERFECT_TOL_DP * sc;
    }

    public void pause() {
        running = false;
        try { if (thread!=null) thread.join(2000); } catch (InterruptedException ignored) {}
    }
    public void resume() {
        running = true;
        thread  = new Thread(this);
        thread.start();
    }

    // ── Game loop ─────────────────────────────────────────────────────────
    @Override public void run() {
        while (running) {
            long t0 = System.currentTimeMillis();

            // Consume input flags (safe — only game thread writes game state)
            if (flagInit)   { init();           flagInit=false; }
            if (flagToggle) { darkMode=!darkMode; flagToggle=false; }

            if ("start".equals(phase)) updatePlanes();
            else update();

            Canvas c = sfHolder.lockCanvas();
            if (c != null) { render(c); sfHolder.unlockCanvasAndPost(c); }

            long sleep = 16 - (System.currentTimeMillis()-t0);
            if (sleep>0) try { Thread.sleep(sleep); } catch (InterruptedException e) { break; }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────
    private float ws(float wy) { return wy - camOffset; }   // world → screen
    private float sw(float sy) { return sy + camOffset; }   // screen → world
    private float bw(int t)    { return Math.round(BLK * TYPE_W[t]); }

    private int pickType() {
        float r = rng.nextFloat();
        if (r<.06f) return T_GOLDEN;
        if (r<.18f) return T_FRAGILE;
        if (r<.32f) return T_HEAVY;
        if (r<.42f) return T_STICKY;
        return T_STANDARD;
    }

    // ── Planes ────────────────────────────────────────────────────────────
    private Plane makePlane() {
        Plane p=new Plane();
        p.dir  = rng.nextFloat()<.5f?1:-1;
        p.x    = p.dir>0?-110:W+110;
        p.y    = H*(0.04f+rng.nextFloat()*0.22f);
        p.spd  = (0.55f+rng.nextFloat()*0.7f)*sc;
        p.sc   = 0.55f+rng.nextFloat()*0.55f;
        p.delay= rng.nextFloat()*600;
        return p;
    }
    private void initPlanes() {
        planes.clear();
        for (int i=0;i<3;i++) { Plane p=makePlane(); p.x=rng.nextFloat()*W; p.delay=0; planes.add(p); }
    }
    private void updatePlanes() {
        for (int i=0;i<planes.size();i++) {
            Plane p=planes.get(i);
            if (p.delay>0){p.delay--;continue;}
            p.x+=p.dir*p.spd;
            if ((p.dir>0&&p.x>W+120)||(p.dir<0&&p.x<-120)) planes.set(i,makePlane());
        }
    }

    // ── Init ──────────────────────────────────────────────────────────────
    private void init() {
        score=0; instability=0; craneSpd=1.6f;
        camOffset=0; camTarget=0;
        // Reset all unified physics state
        comX=W/2f; tiltAngle=0; tiltTarget=0; wobblePhase=0; normOff=0;
        shakeMag=0; shakeDur=0; shakeX=0; shakeY=0;
        particles.clear(); flashA=0;
        collapsing.clear(); falling=null;
        tower.clear();
        float baseW=bw(T_STANDARD);
        // Base block centred on screen — Block(cx, wy, w, type, seed)
        tower.add(new Block(W/2f, H-BLK-52*sc, baseW, T_STANDARD, -1));
        comX=W/2f;
        nextType  = pickType();
        craneType = nextType;
        nextType  = pickType();
        spawnCrane();
        phase = "crane";
    }

    // ── Spawn crane ───────────────────────────────────────────────────────
    private void spawnCrane() {
        craneSpd = Math.min(craneSpd + 0.05f + rng.nextFloat()*0.12f, 4.8f);
        float spd=craneSpd*sc, minX=W*CR_MIN, maxX=W*CR_MAX;
        craneX  = rng.nextFloat()<.5f?minX:maxX;
        craneVx = craneX<W/2f?spd:-spd;
        craneType=nextType; nextType=pickType();
    }

    // ── Drop ──────────────────────────────────────────────────────────────
    private void dropBlock() {
        if (!"crane".equals(phase)) return;
        float w=bw(craneType);
        // craneX is the crane trolley centre — becomes the falling block's cx
        falling=new FallingBlock(craneX, sw(SPAWN_Y), w, craneType, tower.size());
        phase="falling";
    }

    // ── Land ──────────────────────────────────────────────────────────────
    // All maths use cx (centre x) exclusively — no left-edge mixing.
    private void land() {
        FallingBlock fb  = falling;
        Block        top = tower.get(tower.size()-1);

        // ── 1. Rotate top block centre to its VISUAL position ────────────
        // The tower is rendered with c.rotate(finalTilt) around the base-bottom pivot.
        // Physics must use the same rotated position — otherwise a block that misses
        // the visual tower can still register as a hit (or vice-versa).
        Block base   = tower.get(0);
        float θ      = (float) Math.toRadians(finalTilt);
        float cosθ   = (float) Math.cos(θ);
        float sinθ   = (float) Math.sin(θ);
        // Vector from pivot (bottom-centre of base) to top block centre, in world space.
        // Y increases downward; pivot is at base.wy + BLK; top centre is at top.wy + BLK/2.
        float dx     = top.cx - base.cx;
        float dy     = (top.wy + BLK / 2f) - (base.wy + BLK);  // negative — top is above pivot
        float visualTopCx = base.cx + dx * cosθ - dy * sinθ;

        // ── 2. Offset and overlap using visual (rotated) position ─────────
        float offset = fb.cx - visualTopCx;

        float topL = visualTopCx - top.w / 2f,  topR = visualTopCx + top.w / 2f;
        float fbL  = fb.cx       - fb.w  / 2f,  fbR  = fb.cx       + fb.w  / 2f;
        float oL   = Math.max(topL, fbL),        oR   = Math.min(topR, fbR);
        float oW   = oR - oL;

        // ── 3. Miss check — zero overlap OR less than MIN_OVERLAP_RATIO of block width.
        // This prevents a block that barely clips the edge of the tower from counting.
        if (oW <= 0 || oW < fb.w * MIN_OVERLAP_RATIO) {
            burst(fb.cx, ws(fb.wy), TYPE_WIN[fb.type], 25, 8*sc);
            SoundManager.playCollapse(); shake(20, 40); endGame(); return;
        }

        // ── 4. Perfect detection (spec validation rule) ───────────────────
        // Must be within tolerance AND centre must be within the top block's
        // footprint — prevents "perfect" calls from blocks that barely clip.
        boolean perfect = (Math.abs(offset) <= PERFECT_TOL)
                       && (Math.abs(offset) <= top.w / 2f);

        // ── 5. Determine placed centre ────────────────────────────────────
        // Full block retained. On perfect: snap to visual centre of top block.
        float newCx = perfect ? visualTopCx : fb.cx;

        // ── 6. Place block ────────────────────────────────────────────────
        float newWY = top.wy - BLK;
        Block placed = new Block(newCx, newWY, fb.w, fb.type, tower.size());
        tower.add(placed);
        camTarget = Math.min(camTarget, newWY - H*CAM_START);

        // ── 7. Update COM (sum of all block centres / count) ──────────────
        comX = computeCOM();

        // ── 8. Instability derived from COM vs base support region ────────
        // This replaces ALL previous random accumulation.
        // base is already declared at the top of this method.
        float baseHW = base.w / 2f;
        normOff      = Math.max(-1f, Math.min(1f, (comX - base.cx) / baseHW));
        instability  = Math.abs(normOff) * MAX_INST;

        // Tower collapses when COM exits the base footprint entirely
        if (Math.abs(comX - base.cx) > baseHW) { endGame(); return; }

        // ── 9. Scoring ────────────────────────────────────────────────────
        float missRatio = 1f - oW / fb.w;  // 0 = full overlap, 1 = near-miss
        String ftxt; int fcol;
        if (fb.type==T_GOLDEN)   {score+=2;ftxt="★ PENTHOUSE ★  ×2";fcol=0xFFF9CA24;SoundManager.playGolden();shake(5,10);}
        else if (perfect)         {score+=2;ftxt="✦ PERFECT ✦  ×2";fcol=0xFFF9CA24;SoundManager.playPerfect();}
        else if (missRatio>0.55f) {score+=1;ftxt="⚡ DANGER  +1";  fcol=0xFFFF4757;SoundManager.playDanger();shake(10,18);}
        else if (missRatio>0.28f) {score+=1;ftxt="🔥 RISKY  +1";  fcol=0xFFFF6348;SoundManager.playRisky();shake(5,10);}
        else                      {score+=1;ftxt="+1";             fcol=0xFF2ED573;SoundManager.playPlace();}
        flashTxt=ftxt; flashCol=fcol; flashA=1;
        burst(placed.cx, ws(newWY), TYPE_WIN[fb.type], perfect?6:10, perfect?2*sc:4*sc);

        phase="settling"; settleTimer=30;
    }

    // ── Centre-of-mass ────────────────────────────────────────────────────
    private float computeCOM() {
        if (tower.isEmpty()) return W/2f;
        float sum = 0;
        for (Block b : tower) sum += b.cx;
        return sum / tower.size();
    }

    // ── End game ──────────────────────────────────────────────────────────
    private void endGame() {
        if (score>best){best=score;prefs.edit().putInt("best",best).apply();}
        SoundManager.playCollapse(); shake(22,50);
        collapsing.clear();
        for (int i=0;i<tower.size();i++) {
            Block b=tower.get(i);
            float ratio=i/(float)Math.max(tower.size()-1,1);
            CollapsingBlock cb=new CollapsingBlock();
            cb.x=b.x; cb.y=ws(b.wy); cb.w=b.w;  // b.x is left edge = b.cx - b.w/2
            cb.vy=(-1.2f-ratio*2.8f)*sc; cb.vx=(rng.nextFloat()-.5f)*(1.5f+ratio*4)*sc;
            cb.rot=0; cb.rotSpd=(rng.nextFloat()-.5f)*0.09f*(0.4f+ratio);
            cb.type=b.type; cb.seed=b.seed; cb.alpha=1;
            collapsing.add(cb);
        }
        collapseStart=System.currentTimeMillis();
        phase="collapsing";
    }

    private void shake(float mag,float dur){shakeMag=mag*sc;shakeDur=dur;}

    private void burst(float x,float y,int col,int n,float maxR) {
        for (int i=0;i<n;i++) {
            Particle p=new Particle();
            p.x=x;p.y=y;
            p.vx=(rng.nextFloat()-.5f)*7*sc; p.vy=(rng.nextFloat()-.5f)*7*sc-2*sc;
            p.alpha=1; p.decay=0.025f+rng.nextFloat()*0.02f;
            p.r=2*sc+rng.nextFloat()*maxR; p.col=col;
            particles.add(p);
        }
    }

    // ── Update ────────────────────────────────────────────────────────────
    private void update() {
        if (flagDrop)  { dropBlock();             flagDrop=false;  }
        if (flagDebug) { debugMode=!debugMode;    flagDebug=false; }

        // Particles
        for (Iterator<Particle> it=particles.iterator();it.hasNext();) {
            Particle p=it.next();
            p.x+=p.vx;p.y+=p.vy;p.vy+=0.13f*sc;p.alpha-=p.decay;p.r*=0.97f;
            if (p.alpha<=0) it.remove();
        }

        // Screen shake
        if (shakeDur>0){shakeX=(rng.nextFloat()-.5f)*shakeMag;shakeY=(rng.nextFloat()-.5f)*shakeMag;shakeDur--;shakeMag*=0.88f;}
        else {shakeX=0;shakeY=0;}

        flashA=Math.max(0,flashA-0.016f);
        camOffset+=(camTarget-camOffset)*("settling".equals(phase)?0.14f:0.055f);

        // ── Unified tilt/wobble from COM — runs every frame ────────────────
        // instability and normOff are updated in land(); here we just smooth
        // tilt and advance the wobble phase.  No random spikes, ever.
        if (!tower.isEmpty()&&!"collapsing".equals(phase)&&!"over".equals(phase)) {
            // Apply deadzone to tilt — tiny COM offsets produce zero lean
            float tiltNorm = Math.max(0f, Math.abs(normOff) - WOBBLE_DEADZONE)
                           / (1f - WOBBLE_DEADZONE);
            tiltTarget  = Math.signum(normOff) * tiltNorm * MAX_TILT_DEG;
            tiltAngle  += (tiltTarget - tiltAngle) * TILT_SMOOTH;
            wobblePhase+= WOBBLE_SPEED;

            // Compute finalTilt here — shared by drawTower() and land() so they are always in sync
            int lvl = score / 5;
            float instFactor = 1f + lvl * 0.05f;
            float wobbleNorm = Math.max(0f, Math.abs(normOff) - WOBBLE_DEADZONE)
                             / (1f - WOBBLE_DEADZONE);
            float wobbleAmp  = (score >= 3 ? wobbleNorm : 0f) * MAX_WOBBLE_DEG * instFactor;
            finalTilt = tiltAngle + (float)(Math.sin(wobblePhase) * wobbleAmp);
        }

        // Crane
        if ("crane".equals(phase)) {
            craneX+=craneVx;
            float hw=bw(craneType)/2f, minX=W*CR_MIN+hw, maxX=W*CR_MAX-hw;
            if (craneX<minX){craneX=minX;craneVx=Math.abs(craneVx);}
            if (craneX>maxX){craneX=maxX;craneVx=-Math.abs(craneVx);}
        }

        // Falling block — vx=0, falls straight down
        if ("falling".equals(phase)&&falling!=null) {
            falling.wy+=falling.vy; falling.vy+=G;
            // x (left edge) stays in sync with cx (no drift)
            falling.x=falling.cx-falling.w/2f;

            Block top=tower.get(tower.size()-1);
            float landY=top.wy-BLK;
            if (falling.wy>=landY){falling.wy=landY;land();}
            if (ws(falling.wy)>H+100) endGame();
        }

        if ("settling".equals(phase)&&--settleTimer<=0){spawnCrane();phase="crane";}

        if ("collapsing".equals(phase)) {
            for (CollapsingBlock b:collapsing){
                b.vy+=G*1.05f;b.y+=b.vy;b.x+=b.vx;b.vx*=0.992f;
                b.rot+=b.rotSpd;
                if (b.y>H+BLK) b.alpha=Math.max(0,b.alpha-0.055f);
            }
            if (System.currentTimeMillis()-collapseStart>=1300){collapsing.clear();phase="over";}
        }

        updatePlanes();
    }

    // ── Touch ─────────────────────────────────────────────────────────────
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action=e.getAction();
        if (action==MotionEvent.ACTION_DOWN) {
            if (modeBtn.contains(e.getX(),e.getY())){flagToggle=true;return true;}
            if (debugBtn.contains(e.getX(),e.getY())){flagDebug=true;return true;}
            if ("start".equals(phase)||"over".equals(phase)){flagInit=true;flagStartProtect=true;return true;}
            flagStartProtect=false;
            return true;
        }
        if (action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL) {
            if (flagStartProtect){flagStartProtect=false;return true;}
            if ("crane".equals(phase)) flagDrop=true;
            return true;
        }
        return super.onTouchEvent(e);
    }

    // ═════════════════════════════════════════════════════════════════════
    // RENDERING
    // ═════════════════════════════════════════════════════════════════════
    private void render(Canvas c) {
        c.drawColor(0xFF000000);
        c.save();
        if (shakeX!=0||shakeY!=0) c.translate(shakeX,shakeY);
        switch (phase) {
            case "start": drawStart(c); break;
            case "over":  drawBG(c); drawOver(c); break;
            default:
                drawBG(c);
                if ("collapsing".equals(phase)) drawCollapsing(c);
                else {
                    drawTower(c);
                    if ("falling".equals(phase)&&falling!=null) drawFalling(c);
                    if ("crane".equals(phase))   drawCrane(c);
                }
                drawParticles(c);
                drawHUD(c);
        }
        c.restore();
    }

    // ── drawBuilding ──────────────────────────────────────────────────────
    private void drawBuilding(Canvas c,float x,float y,float w,int type,float alpha,int seed) {
        if (y>H+80||y<-BLK-20||w<=0) return;
        int a=(int)(alpha*255);
        float sw=Math.max(1,(float)Math.floor(w*0.16f));

        fp.setColor(TYPE_COL[type][1]); fp.setAlpha(a);
        c.drawRect(x+w-sw,y,x+w,y+BLK,fp);
        fp.setColor(TYPE_COL[type][0]); fp.setAlpha(a);
        c.drawRect(x,y,x+w-sw,y+BLK,fp);
        fp.setColor(0x52000000); fp.setAlpha(a);
        c.drawRect(x,y,x+w,y+5*sc,fp);

        if (seed>=0) { // rooftop nub (not base)
            fp.setColor(0x47000000); fp.setAlpha(a);
            float dw=Math.max(6*sc,w*0.12f);
            c.drawRect(x+w*0.14f,y-5*sc,x+w*0.14f+dw,y,fp);
            if (w>90*sc) c.drawRect(x+w*0.58f,y-4*sc,x+w*0.58f+dw*0.75f,y,fp);
        }
        if (type==T_FRAGILE) {
            fp.setColor(0x1A64D2FF);fp.setAlpha(a);c.drawRect(x,y+5*sc,x+w-sw,y+BLK,fp);
        }
        if (type==T_GOLDEN) {
            fp.setColor(0x26FFDC32);fp.setAlpha(a);c.drawRect(x,y+5*sc,x+w-sw,y+BLK,fp);
            fp.setStyle(Paint.Style.STROKE);fp.setColor(0x8CFFDC32);fp.setAlpha(a);
            fp.setStrokeWidth(1.5f*sc);c.drawRect(x+1,y+1,x+w-1,y+BLK-1,fp);
            fp.setStyle(Paint.Style.FILL);
        }
        drawWindows(c,x,y,w-sw,type,seed,a);
        fp.setAlpha(255);
    }

    private void drawWindows(Canvas c,float bx,float by,float bw,int type,int seed,int alpha) {
        float PX=7*sc,PT=12*sc,PB=8*sc,GX=4*sc,GY=5*sc; int ROWS=3;
        float WIN_H=Math.max(8*sc,(float)Math.floor((BLK-PT-PB-GY*(ROWS-1))/ROWS));
        int cols=Math.max(2,(int)Math.floor((bw-PX*2+GX)/(12*sc+GX)));
        float winW=Math.max(7*sc,(float)Math.floor((bw-PX*2-(cols-1)*GX)/cols));
        int s=Math.max(0,seed);
        for (int row=0;row<ROWS;row++) {
            float wy=by+PT+row*(WIN_H+GY);
            if (wy+WIN_H>by+BLK-PB) continue;
            for (int col=0;col<cols;col++) {
                float wx=bx+PX+col*(winW+GX);
                boolean lit=((s*7+row*13+col*31)%19)>5;
                boolean warm=((s*11+row*5+col*17)%7)>2;
                if (lit) {
                    fp.setColor(type==T_FRAGILE?0xFFB3E5FC:type==T_GOLDEN?0xFFFFFDE7:warm?0xFFFFE082:0xFFFFCC42);
                    fp.setAlpha(alpha);c.drawRect(wx,wy,wx+winW,wy+WIN_H,fp);
                    fp.setColor(0x47FFFFFF);fp.setAlpha(alpha);c.drawRect(wx,wy,wx+winW,wy+2*sc,fp);
                } else {
                    fp.setColor(0x80000000);fp.setAlpha(alpha);c.drawRect(wx,wy,wx+winW,wy+WIN_H,fp);
                }
            }
        }
    }

    // ── drawTower ─────────────────────────────────────────────────────────
    private void drawTower(Canvas c) {
        int n=tower.size();
        if (n==0) return;

        Block base=tower.get(0);

        // finalTilt is computed every frame in update() — rendering just consumes it

        float pivotX=base.cx;
        float pivotY=ws(base.wy)+BLK; // bottom of base in screen y

        c.save();
        c.rotate(finalTilt, pivotX, pivotY);

        for (int i=0;i<n;i++) {
            Block b=tower.get(i);
            drawBuilding(c, b.x, ws(b.wy), b.w, b.type, 1, b.seed);
        }

        // Danger cracks on top block — fixed positions, no jitter
        if (instability>35) {
            Block top=tower.get(n-1);
            float sy=ws(top.wy), t=(instability-35)/65f;
            fp.setStyle(Paint.Style.STROKE);fp.setColor(0xFFFF4757);
            fp.setAlpha((int)(t*0.6f*255));fp.setStrokeWidth(1.3f*sc);
            float[] cxFrac={0.20f,0.42f,0.63f,0.80f};
            float[] tiltFrac={1f,-1f,1f,-1f};
            for (int i=0;i<4;i++) {
                float cx=top.x+top.w*cxFrac[i];
                c.drawLine(cx, sy+4*sc, cx+tiltFrac[i]*t*5*sc, sy+BLK-4*sc, fp);
            }
            fp.setStyle(Paint.Style.FILL);fp.setAlpha(255);
        }

        c.restore();

        // Debug overlay — drawn without rotation, in screen space
        if (debugMode) drawDebug(c);
    }

    // ── drawDebug ─────────────────────────────────────────────────────────
    // Renders COM line, base support region, and block centre dots.
    private void drawDebug(Canvas c) {
        if (tower.isEmpty()) return;
        Block base=tower.get(0);
        float baseL=base.cx-base.w/2f, baseR=base.cx+base.w/2f;

        // COM vertical line — red
        fp.setStyle(Paint.Style.FILL);
        fp.setColor(0xCCFF2222);
        c.drawRect(comX-2*sc, 0, comX+2*sc, H, fp);

        // Base support region — green fill
        fp.setColor(0x3300CC44);
        c.drawRect(baseL, 0, baseR, H, fp);
        // Left/right support edge lines
        fp.setColor(0xCC00CC44);
        c.drawRect(baseL, H*0.3f, baseL+2*sc, H, fp);
        c.drawRect(baseR-2*sc, H*0.3f, baseR, H, fp);

        // Block centre dots — yellow
        fp.setColor(0xCCFFDD00);
        for (Block b : tower) c.drawCircle(b.cx, ws(b.wy)+BLK/2f, 4*sc, fp);

        // Stats text
        tp.setTextAlign(Paint.Align.LEFT);tp.setTextSize(H*0.013f);
        tp.setColor(0xCCFFFFFF);
        c.drawText(String.format("COM %.0f  off %.2f  tilt %.1f°  inst %.0f",
                comX, normOff, tiltAngle, instability), 8*sc, H-22*sc, tp);
        fp.setAlpha(255);
    }

    // ── drawCrane ─────────────────────────────────────────────────────────
    private void drawCrane(Canvas c) {
        float w=bw(craneType),bx=craneX-w/2f; // craneX = centre
        float rY=CRANE_Y-4*sc,rH=8*sc;
        fp.setColor(0xFFE65100);c.drawRect(0,rY+rH-2*sc,W,rY+rH,fp);
        fp.setColor(0xFFF9A825);c.drawRect(0,rY,W,rY+rH,fp);
        fp.setColor(0xFFFDD835);c.drawRect(0,rY,W,rY+2*sc,fp);
        float tW=22*sc,tH=16*sc;
        fp.setColor(0xFFE65100);c.drawRect(craneX-tW/2,rY-tH+2*sc,craneX+tW/2,rY+2*sc,fp);
        fp.setColor(0xFFFF8F00);c.drawRect(craneX-tW/2,rY-tH+2*sc,craneX+tW/2,rY-tH+6*sc,fp);
        fp.setColor(0xFF212121);
        c.drawCircle(craneX-6*sc,rY+2*sc,3*sc,fp);c.drawCircle(craneX+6*sc,rY+2*sc,3*sc,fp);
        fp.setStyle(Paint.Style.STROKE);fp.setColor(0xFFBDBDBD);fp.setStrokeWidth(2*sc);
        c.drawLine(craneX,rY+rH,craneX,SPAWN_Y-2*sc,fp);
        fp.setStyle(Paint.Style.FILL);fp.setColor(0xFF9E9E9E);c.drawCircle(craneX,SPAWN_Y-2*sc,4*sc,fp);

        drawBuilding(c,bx,SPAWN_Y,w,craneType,1,999);
        String ico=TYPE_ICO[craneType];
        if (ico!=null){tp.setTextAlign(Paint.Align.CENTER);tp.setTextSize(BLK*0.42f);c.drawText(ico,craneX,SPAWN_Y-6*sc,tp);}

        // Landing previews — all derived from cx (centre) coordinates
        Block top=tower.get(tower.size()-1);
        float topL=top.cx-top.w/2f, topR=top.cx+top.w/2f;
        float fbL=craneX-w/2f,      fbR=craneX+w/2f;
        float oL=Math.max(topL,fbL), oR=Math.min(topR,fbR);

        float landSY=ws(top.wy-BLK);
        // Ghost of full block at landing y
        fp.setColor(TYPE_COL[craneType][0]);fp.setAlpha(38);
        c.drawRect(bx,landSY,bx+w,landSY+BLK,fp);
        // Overlap highlight on current top block surface
        if (oR>oL){fp.setAlpha(28);c.drawRect(oL,ws(top.wy),oR,ws(top.wy)+BLK,fp);}
        fp.setAlpha(255);
    }

    // ── drawFalling / drawCollapsing / drawParticles ───────────────────────
    private void drawFalling(Canvas c) {
        // Straight-down trajectory guide; uses falling.x (= cx - w/2, synced in update)
        Block top=tower.get(tower.size()-1);
        float landY=ws(top.wy-BLK);
        float curY=ws(falling.wy)+BLK;
        if (landY>curY) {
            fp.setColor(0x14FFFFFF);
            c.drawRect(falling.x, curY, falling.x+falling.w, landY, fp);
            fp.setAlpha(255);
        }
        drawBuilding(c, falling.x, ws(falling.wy), falling.w, falling.type, 1, falling.seed);
    }
    private void drawCollapsing(Canvas c) {
        for (CollapsingBlock b:collapsing) {
            c.save();c.translate(b.x+b.w/2,b.y+BLK/2);c.rotate((float)Math.toDegrees(b.rot));
            drawBuilding(c,-b.w/2,-BLK/2,b.w,b.type,b.alpha,b.seed);c.restore();
        }
    }
    private void drawParticles(Canvas c) {
        for (Particle p:particles){fp.setColor(p.col);fp.setAlpha((int)(p.alpha*255));c.drawCircle(p.x,p.y,p.r,fp);}
        fp.setAlpha(255);
    }

    // ── drawPlane ─────────────────────────────────────────────────────────
    private void drawPlane(Canvas c,Plane p) {
        if (p.delay>0) return;
        c.save();c.translate(p.x,p.y);c.scale(p.dir*p.sc,p.sc);
        fp.setColor(darkMode?0xFFCCCCCC:0xFF888888);fp.setAlpha(160);
        c.drawRect(-18*sc,-4*sc,18*sc,4*sc,fp);
        c.drawRect(-4*sc,-12*sc,12*sc,0,fp);
        c.drawRect(10*sc,-7*sc,18*sc,-3*sc,fp);
        fp.setAlpha(255);c.restore();
    }

    // ── drawBG ────────────────────────────────────────────────────────────
    private void drawBG(Canvas c) {
        if (darkMode) {
            fp.setShader(new LinearGradient(0,0,0,H,new int[]{0xFF0A0F1E,0xFF060A14,0xFF030508},
                new float[]{0,.6f,1}, Shader.TileMode.CLAMP));
            c.drawRect(0,0,W,H,fp);fp.setShader(null);
            float alt=Math.max(0,-camOffset/100f);
            float sa=Math.min(.8f,.15f+alt*.1f);
            fp.setAlpha((int)(sa*255));fp.setColor(0xFFFFFFFF);
            for (int i=0;i<70;i++){float sx=(i*137+31)%W,sy=(i*191+17)%(H*.72f),ss=i%3==0?2*sc:sc;c.drawRect(sx,sy,sx+ss,sy+ss,fp);}
            float ma=Math.min(1,.3f+alt*.04f);
            fp.setColor(0xFFFFF9C4);fp.setAlpha((int)(ma*255));c.drawCircle(W*.82f,H*.1f,Math.min(W,H)*.048f,fp);
        } else {
            fp.setShader(new LinearGradient(0,0,0,H,0xFF42A5F5,0xFFBBDEFB,Shader.TileMode.CLAMP));
            c.drawRect(0,0,W,H,fp);fp.setShader(null);
            fp.setAlpha(255);fp.setColor(0xFFFFF176);c.drawCircle(W*.82f,H*.08f,Math.min(W,H)*.052f,fp);
            drawClouds(c);
        }
        fp.setAlpha(255);
        for (Plane p:planes) drawPlane(c,p);

        float parallaxY=camOffset*.2f;
        fp.setColor(darkMode?0xFF0C121E:Color.argb(140,180,205,225));
        for (int[] b:BGBLDG){float bx=W*b[0]/100f,bw2=W*b[1]/100f,bh=H*b[2]/100f;c.drawRect(bx,H-52*sc-bh-parallaxY,bx+bw2,H+10,fp);}

        float gSY=ws(H-52*sc);
        if (gSY<H+30){
            float gy=Math.max(0,gSY);
            if (darkMode){fp.setColor(0xFF1A1F2E);c.drawRect(0,gy,W,H,fp);fp.setColor(Color.argb(20,255,255,255));c.drawRect(0,gy,W,gy+2*sc,fp);}
            else{fp.setColor(0xFF5D4037);c.drawRect(0,gy+22*sc,W,H,fp);fp.setColor(0xFF388E3C);c.drawRect(0,gy,W,gy+26*sc,fp);fp.setColor(0xFF43A047);c.drawRect(0,gy,W,gy+6*sc,fp);}
        }
    }

    private void drawClouds(Canvas c) {
        cloudOff+=0.12f;
        float[][] clouds={{.1f,.10f,.9f},{.45f,.07f,1.1f},{.72f,.13f,.8f},{.25f,.18f,.7f},{.62f,.22f,1f}};
        for (int i=0;i<clouds.length;i++){
            float cx=((clouds[i][0]*W+cloudOff*(.4f+i*.1f))%(W+120))-60,cy=clouds[i][1]*H,r=clouds[i][2]*W*.09f;
            fp.setColor(Color.argb(178,255,255,255));
            c.drawCircle(cx,cy,r,fp);c.drawCircle(cx+r*.7f,cy+r*.15f,r*.75f,fp);c.drawCircle(cx-r*.6f,cy+r*.2f,r*.6f,fp);
        }
    }

    // ── drawHUD ───────────────────────────────────────────────────────────
    private void drawHUD(Canvas c) {
        int textCol=darkMode?0xFFFFFFFF:0xFF1A2A3A;
        int mutedCol=darkMode?Color.argb(71,255,255,255):Color.argb(102,0,40,80);

        tp.setFakeBoldText(true);tp.setTextAlign(Paint.Align.CENTER);tp.setTextSize(H*.056f);tp.setColor(textCol);
        c.drawText(String.valueOf(score),W/2f,50*sc,tp);
        tp.setFakeBoldText(false);tp.setTextSize(H*.017f);tp.setColor(mutedCol);
        c.drawText("BEST  "+best,W/2f,68*sc,tp);

        // Stability bar — value is COM-derived, not accumulated
        float bX=12*sc,bY=20*sc,bW=W*.27f,bH=10*sc;
        fp.setColor(darkMode?Color.argb(23,255,255,255):Color.argb(20,0,0,0));
        c.drawRoundRect(new RectF(bX,bY,bX+bW,bY+bH),5*sc,5*sc,fp);
        float ip=instability/MAX_INST;
        if (ip>0){
            fp.setColor(ip<.4f?0xFF4CAF50:ip<.72f?0xFFFF9800:0xFFF44336);
            if (ip>.85f) fp.setAlpha((int)(178+77*Math.sin(System.currentTimeMillis()/80.0)));
            c.drawRoundRect(new RectF(bX,bY,bX+bW*ip,bY+bH),5*sc,5*sc,fp);
            fp.setAlpha(255);
        }
        tp.setTextAlign(Paint.Align.LEFT);tp.setTextSize(H*.013f);tp.setColor(darkMode?Color.argb(97,255,255,255):Color.argb(128,0,40,80));
        c.drawText("BALANCE",bX,bY-5*sc,tp);  // renamed: reflects COM-balance, not random instability

        tp.setTextAlign(Paint.Align.RIGHT);tp.setColor(mutedCol);
        c.drawText("NEXT: "+TYPE_LBL[nextType],W-14*sc,70*sc,tp);

        if (flashA>0){
            tp.setFakeBoldText(true);tp.setTextAlign(Paint.Align.CENTER);tp.setTextSize(H*.052f);
            tp.setColor(flashCol);tp.setAlpha((int)(flashA*255));c.drawText(flashTxt,W/2f,H*.37f,tp);
            tp.setAlpha(255);tp.setFakeBoldText(false);
        }

        int floors=tower.size()-1;
        if (floors>0){tp.setTextAlign(Paint.Align.RIGHT);tp.setTextSize(H*.015f);tp.setColor(mutedCol);tp.setAlpha(255);c.drawText(floors+" floors",W-14*sc,H-10*sc,tp);}

        // Dark/light mode button
        float bnX=W-52*sc,bnY=6*sc,bnW=44*sc,bnH=28*sc;
        modeBtn.set(bnX,bnY,bnX+bnW,bnY+bnH);
        fp.setColor(darkMode?Color.argb(31,255,255,255):Color.argb(26,0,0,0));
        c.drawRoundRect(modeBtn,14*sc,14*sc,fp);
        tp.setTextAlign(Paint.Align.CENTER);tp.setTextSize(bnH*.75f);tp.setColor(0xFFFFFFFF);tp.setAlpha(200);
        c.drawText(darkMode?"☀":"☾",bnX+bnW/2,bnY+bnH*.8f,tp);tp.setAlpha(255);

        // Debug toggle button (bottom-left) — tap to show COM/support overlay
        float dbX=6*sc,dbY=H-38*sc,dbW=38*sc,dbH=24*sc;
        debugBtn.set(dbX,dbY,dbX+dbW,dbY+dbH);
        fp.setColor(debugMode?0xCC004400:Color.argb(20,255,255,255));
        c.drawRoundRect(debugBtn,8*sc,8*sc,fp);
        tp.setTextAlign(Paint.Align.CENTER);tp.setTextSize(dbH*.55f);
        tp.setColor(debugMode?0xFF00FF44:Color.argb(100,255,255,255));
        c.drawText("DBG",dbX+dbW/2,dbY+dbH*.75f,tp);
    }

    // ── drawStart ─────────────────────────────────────────────────────────
    private void drawStart(Canvas c) {
        if (darkMode){
            fp.setColor(0xFF050A14);c.drawRect(0,0,W,H,fp);
            fp.setAlpha(140);fp.setColor(0xFFFFFFFF);
            for (int i=0;i<60;i++){float sx=(i*137+31)%W,sy=(i*191+17)%(H*.55f),ss=i%3==0?2*sc:sc;c.drawRect(sx,sy,sx+ss,sy+ss,fp);}
            fp.setAlpha(255);
        } else {
            fp.setShader(new LinearGradient(0,0,0,H,0xFF42A5F5,0xFFBBDEFB,Shader.TileMode.CLAMP));
            c.drawRect(0,0,W,H,fp);fp.setShader(null);drawClouds(c);
        }
        for (Plane p:planes) drawPlane(c,p);
        fp.setColor(darkMode?0xFF0A1020:Color.argb(128,150,190,220));
        for (int[] b:BGBLDG) c.drawRect(W*b[0]/100f,H-H*b[2]/100f-48*sc,W*b[0]/100f+W*b[1]/100f,H,fp);
        fp.setColor(darkMode?0xFF1A1F2E:0xFF388E3C);c.drawRect(0,H-50*sc,W,H,fp);

        int[] prev={T_STANDARD,T_HEAVY,T_FRAGILE,T_STICKY};
        for (int i=0;i<4;i++) drawBuilding(c,W/2f-bw(prev[i])/2,H*.46f-i*(BLK+2*sc),bw(prev[i]),prev[i],.52f,i*37);

        int titleCol=darkMode?0xFFFFFFFF:0xFF0D2137;
        tp.setFakeBoldText(true);tp.setTextAlign(Paint.Align.CENTER);tp.setTextSize(H*.1f);tp.setColor(titleCol);
        c.drawText("TOWER",W/2f,H*.12f,tp);
        c.drawText("STAX",W/2f,H*.22f,tp);
        if (best>0){tp.setTextSize(H*.024f);tp.setColor(0xFFFFD600);c.drawText("BEST  "+best,W/2f,H*.275f,tp);}

        float cW=W*.82f,cH=H*.23f,cX=(W-cW)/2,cY=H*.3f;
        fp.setColor(darkMode?Color.argb(51,255,255,255):Color.argb(51,0,40,80));
        c.drawRoundRect(new RectF(cX,cY,cX+cW,cY+cH),16*sc,16*sc,fp);
        tp.setFakeBoldText(true);tp.setTextSize(H*.022f);tp.setColor(darkMode?0xFF4FC3F7:0xFF0288D1);
        c.drawText("HOW TO PLAY",W/2f,cY+H*.028f,tp);

        String[] lines={"▸ Tap to drop the building","","▸ Land anywhere → +1","▸ Perfect centre → ×2","▸ Instability fills → collapse!"};
        tp.setFakeBoldText(false);tp.setTextSize(H*.019f);tp.setColor(darkMode?Color.argb(199,255,255,255):Color.argb(209,0,30,70));
        float ly=cY+H*.066f;
        for (String line:lines){if(!line.isEmpty())c.drawText(line,W/2f,ly,tp);ly+=H*.038f;}

        float pulse=(float)(.5+.5*Math.sin(System.currentTimeMillis()/500.0));
        tp.setFakeBoldText(true);tp.setTextSize(H*.035f);tp.setColor(Color.argb((int)(pulse*255),255,255,255));
        c.drawText("TAP  TO  START",W/2f,H*.81f,tp);

        float bnX=W-52*sc,bnY=6*sc,bnW=44*sc,bnH=28*sc;
        modeBtn.set(bnX,bnY,bnX+bnW,bnY+bnH);
        fp.setColor(darkMode?Color.argb(31,255,255,255):Color.argb(26,0,0,0));
        c.drawRoundRect(modeBtn,14*sc,14*sc,fp);
        tp.setFakeBoldText(false);tp.setTextSize(bnH*.75f);tp.setColor(0xFFFFFFFF);
        c.drawText(darkMode?"☀":"☾",bnX+bnW/2,bnY+bnH*.8f,tp);
    }

    // ── drawOver ──────────────────────────────────────────────────────────
    private void drawOver(Canvas c) {
        fp.setColor(Color.argb(160,10,10,20));c.drawRect(0,0,W,H,fp);
        tp.setFakeBoldText(true);tp.setTextAlign(Paint.Align.CENTER);
        tp.setTextSize(H*.072f);tp.setColor(0xFFFF4757);c.drawText("COLLAPSED!",W/2f,H*.22f,tp);
        tp.setTextSize(H*.18f);tp.setColor(0xFFFFFFFF);c.drawText(String.valueOf(score),W/2f,H*.52f,tp);
        if (score>0&&score>=best){tp.setTextSize(H*.032f);tp.setColor(0xFFFFD600);c.drawText("✨  NEW BEST!",W/2f,H*.61f,tp);}
        else{tp.setTextSize(H*.021f);tp.setColor(Color.argb(77,255,255,255));c.drawText("BEST  "+best,W/2f,H*.61f,tp);}
        tp.setTextSize(H*.018f);tp.setColor(Color.argb(102,255,255,255));c.drawText((tower.size()-1)+" floors",W/2f,H*.68f,tp);
        float pulse=(float)(.5+.5*Math.sin(System.currentTimeMillis()/500.0));
        tp.setTextSize(H*.035f);tp.setColor(Color.argb((int)(pulse*255),255,255,255));c.drawText("TAP  TO  RETRY",W/2f,H*.81f,tp);
    }
}
