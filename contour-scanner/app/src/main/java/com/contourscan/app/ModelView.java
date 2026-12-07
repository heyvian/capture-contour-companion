package com.contourscan.app;

import android.content.Context;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ViewConfiguration;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import static android.opengl.GLES30.*;

final class ModelView extends GLSurfaceView {
    private final Orbit orbit;
    private float lastX;
    private float lastY;
    private float startX;
    private float startY;
    private boolean moved;
    private final int touchSlop;
    private final ScaleGestureDetector scale;

    ModelView(Context context, MeshData mesh, boolean interactive) {
        super(context);
        setEGLContextClientVersion(3);
        setEGLConfigChooser(8, 8, 8, 0, 24, 0);
        setPreserveEGLContextOnPause(true);
        orbit = new Orbit(mesh);
        setRenderer(orbit);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setContentDescription(interactive
                ? "3D preview. Drag to rotate, pinch to zoom, or tap to reset." : null);
        scale = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                queueEvent(() -> orbit.zoom = Math.max(.42f, Math.min(3.8f, orbit.zoom / factor)));
                requestRender();
                return true;
            }
        });
        if (interactive) {
            setOnClickListener(view -> {
                queueEvent(() -> {
                    orbit.yaw = .62f;
                    orbit.pitch = .38f;
                    orbit.zoom = 1f;
                });
                requestRender();
            });
            setOnTouchListener((view, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_UP && !moved) view.performClick();
                return onOrbitTouch(event);
            });
        }
    }

    private boolean onOrbitTouch(MotionEvent event) {
        scale.onTouchEvent(event);
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
            int next = action == MotionEvent.ACTION_POINTER_UP && event.getActionIndex() == 0 ? 1 : 0;
            lastX = event.getX(next);
            lastY = event.getY(next);
            if (action == MotionEvent.ACTION_DOWN) {
                startX = lastX;
                startY = lastY;
                moved = false;
            }
            getParent().requestDisallowInterceptTouchEvent(true);
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            moved = true;
        } else if (action == MotionEvent.ACTION_MOVE && event.getPointerCount() == 1) {
            float x = event.getX();
            float y = event.getY();
            if (!moved && Math.hypot(x - startX, y - startY) < touchSlop) return true;
            moved = true;
            float dx = (x - lastX) / Math.max(1, getWidth());
            float dy = (y - lastY) / Math.max(1, getHeight());
            queueEvent(() -> {
                orbit.yaw -= dx * 5.1f;
                orbit.pitch = Math.max(-1.45f, Math.min(1.45f, orbit.pitch + dy * 3.8f));
            });
            requestRender();
            lastX = x;
            lastY = y;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            getParent().requestDisallowInterceptTouchEvent(false);
        }
        return true;
    }

    private static final class Orbit implements Renderer {
        private final MeshData mesh;
        private final float[] projection = new float[16];
        private final float[] view = new float[16];
        private final float[] transform = new float[16];
        private final float x;
        private final float y;
        private final float z;
        private final float span;
        private SceneGl.Geometry model;
        private SceneGl.Geometry grid;
        float yaw = .62f;
        float pitch = .38f;
        float zoom = 1f;

        Orbit(MeshData mesh) {
            this.mesh = mesh;
            x = (mesh.min[0] + mesh.max[0]) / 2;
            y = (mesh.min[1] + mesh.max[1]) / 2;
            z = (mesh.min[2] + mesh.max[2]) / 2;
            span = Math.max(.08f, Math.max(mesh.extent(0), Math.max(mesh.extent(1), mesh.extent(2))));
        }

        @Override public void onSurfaceCreated(GL10 gl, EGLConfig config) {
            glClearColor(.061f, .097f, .081f, 1);
            glEnable(GL_DEPTH_TEST);
            model = new SceneGl.Geometry();
            model.upload(mesh, false);
            grid = new SceneGl.Geometry();
            grid.upload(gridMesh(), true);
        }

        @Override public void onSurfaceChanged(GL10 gl, int width, int height) {
            glViewport(0, 0, width, height);
            float aspect = (float) width / Math.max(height, 1);
            float fov = aspect < 1 ? 47f : 38f;
            Matrix.perspectiveM(projection, 0, fov, aspect, span * .015f, span * 18);
        }

        @Override public void onDrawFrame(GL10 gl) {
            glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
            float distance = span * 2.2f * zoom;
            float level = (float) Math.cos(pitch) * distance;
            Matrix.setLookAtM(view, 0, x + (float) Math.sin(yaw) * level,
                    y + (float) Math.sin(pitch) * distance, z + (float) Math.cos(yaw) * level,
                    x, y, z, 0, 1, 0);
            Matrix.multiplyMM(transform, 0, projection, 0, view, 0);
            grid.draw(transform, 3, 1f);
            model.draw(transform, mesh.faces() == 0 ? 1 : 0, 3f);
        }

        private MeshData gridMesh() {
            int radius = 10;
            float step = span / 8;
            float floor = mesh.min[1] - span * .025f;
            float bound = step * radius;
            float[] positions = new float[(radius * 2 + 1) * 4 * 3];
            int[] colors = new int[positions.length / 3];
            int index = 0;
            for (int i = -radius; i <= radius; i++) {
                float line = i * step;
                int rgb = i == 0 ? 0x456758 : 0x25382f;
                positions[index * 3] = x - bound;
                positions[index * 3 + 1] = floor;
                positions[index * 3 + 2] = z + line;
                colors[index++] = rgb;
                positions[index * 3] = x + bound;
                positions[index * 3 + 1] = floor;
                positions[index * 3 + 2] = z + line;
                colors[index++] = rgb;
                positions[index * 3] = x + line;
                positions[index * 3 + 1] = floor;
                positions[index * 3 + 2] = z - bound;
                colors[index++] = rgb;
                positions[index * 3] = x + line;
                positions[index * 3 + 1] = floor;
                positions[index * 3 + 2] = z + bound;
                colors[index++] = rgb;
            }
            return new MeshData(positions, colors, new int[0]);
        }
    }
}
