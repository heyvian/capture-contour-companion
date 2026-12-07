package com.contourscan.app;

import android.content.Context;
import android.media.Image;
import android.opengl.GLES11Ext;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.util.Log;
import com.google.ar.core.Anchor;
import com.google.ar.core.Camera;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.Frame;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.TrackingState;
import com.google.ar.core.exceptions.CameraNotAvailableException;
import com.google.ar.core.exceptions.NotYetAvailableException;
import java.nio.FloatBuffer;
import java.util.function.Consumer;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import static android.opengl.GLES30.*;

final class CaptureView extends GLSurfaceView {
    record Status(String title, String hint, int frames, int samples) {}
    record Marker(SubjectTracker.ScreenPoint point, FocusQuality.Result quality) {}

    private final CaptureRenderer renderer;

    CaptureView(Context context, Session session, ScanMode mode, Consumer<Status> status,
                Consumer<Marker> marker) {
        super(context);
        setEGLContextClientVersion(3);
        setEGLConfigChooser(8, 8, 8, 0, 24, 0);
        setPreserveEGLContextOnPause(true);
        renderer = new CaptureRenderer(session, mode, value -> post(() -> status.accept(value)),
                value -> post(() -> marker.accept(value)));
        setRenderer(renderer);
    }

    void begin() {
        queueEvent(() -> renderer.recording = true);
    }

    void returnToScan() {
        queueEvent(() -> renderer.recording = true);
    }

    void setSubjectTracking(boolean enabled) {
        queueEvent(() -> {
            renderer.subjectTracking = enabled;
            renderer.subject.clear();
            renderer.lastAttempt = 0;
            renderer.showMarker(null, 0);
        });
    }

    void selectSubject(float x, float y) {
        queueEvent(() -> {
            if (!renderer.subjectTracking) return;
            renderer.subject.select(new SubjectTracker.ScreenPoint(x, y));
            renderer.lastAttempt = 0;
        });
    }

    void take(Consumer<SparseFusion> callback) {
        queueEvent(() -> {
            renderer.recording = false;
            post(() -> callback.accept(renderer.fusion));
        });
    }

    private final class CaptureRenderer implements Renderer {
        private static final long CAPTURE_INTERVAL = 160_000_000L;
        private static final long MARKER_INTERVAL = 33_000_000L;
        private final Session session;
        private final ScanMode mode;
        private final Consumer<Status> listener;
        private final Consumer<Marker> markerListener;
        private final SubjectTracker subject;
        private final float[] projection = new float[16];
        private final float[] view = new float[16];
        private final float[] anchorTransform = new float[16];
        private final float[] modelView = new float[16];
        private final float[] transform = new float[16];
        private final float[] cameraToScan = new float[16];
        private SceneGl.Geometry cloud;
        private CameraFeed feed;
        private Anchor anchor;
        private Pose previousPose;
        private SparseFusion fusion;
        private boolean recording;
        private boolean textureBound;
        private boolean dimensionsChanged;
        private boolean failed;
        private boolean subjectTracking;
        private int width;
        private int height;
        private int displayRotation = -1;
        private int frames;
        private long lastAttempt;
        private long rawTimestamp;
        private long lastCloudUpdate;
        private Status lastStatus;
        private Marker lastMarker;
        private long lastMarkerTime;

        CaptureRenderer(Session session, ScanMode mode, Consumer<Status> listener, Consumer<Marker> markerListener) {
            this.session = session;
            this.mode = mode;
            this.listener = listener;
            this.markerListener = markerListener;
            subject = new SubjectTracker(session);
        }

        @Override public void onSurfaceCreated(GL10 gl, EGLConfig config) {
            glClearColor(.045f, .066f, .056f, 1);
            feed = new CameraFeed();
            cloud = new SceneGl.Geometry();
            textureBound = false;
            lastCloudUpdate = 0;
            if (fusion != null) cloud.upload(fusion.points(22_000), false);
        }

        @Override public void onSurfaceChanged(GL10 gl, int width, int height) {
            this.width = width;
            this.height = height;
            dimensionsChanged = true;
            glViewport(0, 0, width, height);
        }

        @Override public void onDrawFrame(GL10 gl) {
            if (failed) return;
            glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
            try {
                if (!textureBound) {
                    session.setCameraTextureNames(new int[]{feed.texture});
                    textureBound = true;
                }
                int rotation = getDisplay() == null ? 0 : getDisplay().getRotation();
                if (dimensionsChanged || rotation != displayRotation) {
                    session.setDisplayGeometry(rotation, width, height);
                    displayRotation = rotation;
                    dimensionsChanged = false;
                }
                Frame frame = session.update();
                if (frame.getTimestamp() == 0) return;
                feed.draw(frame);

                Camera camera = frame.getCamera();
                if (camera.getTrackingState() != TrackingState.TRACKING
                        || anchor != null && anchor.getTrackingState() != TrackingState.TRACKING) {
                    subject.invalidateQuality();
                    showMarker(null, frame.getTimestamp());
                    updateStatus("Tracking paused", trackingHint(camera));
                    return;
                }
                if (subjectTracking) {
                    trackedCapture(frame, camera);
                } else if (recording) {
                    capture(frame, camera);
                } else if (fusion == null) {
                    String hint = mode == ScanMode.OBJECT
                            ? "Center the subject. Start about an arm’s length away."
                            : "Aim at a textured surface and move slowly to the side.";
                    updateStatus("Ready to scan", hint);
                }
                if (anchor != null) drawCloud(camera, frame.getTimestamp());
            } catch (CameraNotAvailableException | RuntimeException error) {
                Log.e("Contour", "Capture session stopped", error);
                failed = true;
                showMarker(null, 0);
                updateStatus("Camera session interrupted", frames > 0
                        ? "Tap Finish to keep the captured surfaces."
                        : "Go back and start a new scan.");
            }
        }

        private void capture(Frame frame, Camera camera) {
            if (fusion != null && fusion.isFull()) {
                updateStatus("Scan area full", "Finish to save this scan.");
                return;
            }
            long time = frame.getTimestamp();
            if (time - lastAttempt < CAPTURE_INTERVAL) return;
            lastAttempt = time;
            Pose cameraPose = camera.getPose();
            if (previousPose != null && !viewpointChanged(previousPose, cameraPose)) return;
            try (Image depth = frame.acquireRawDepthImage16Bits()) {
                if (depth.getTimestamp() == rawTimestamp) return;
                try (Image confidence = frame.acquireRawDepthConfidenceImage();
                     Image full = frame.acquireDepthImage16Bits();
                     Image color = frame.acquireCameraImage()) {
                    integrate(frame, cameraPose, new DepthFrame(frame, full, color), depth, confidence);
                }
            } catch (NotYetAvailableException waitingForDepth) {
                if (frames == 0) {
                    updateStatus("Finding depth", "Move sideways slowly and keep the scene well lit.");
                }
            }
        }

        private void trackedCapture(Frame frame, Camera camera) {
            long time = frame.getTimestamp();
            if (!subject.hasSelection()) {
                showMarker(null, time);
                updateStatus("Tap your subject", "Choose a textured area on the object you want to scan.");
                return;
            }
            Pose cameraPose = camera.getPose();
            SubjectTracker.Projection at = subject.project(frame, cameraPose, width, height);
            if (at == null && !subject.isSelecting()) {
                subject.invalidateQuality();
                showMarker(null, time);
                updateStatus("Subject out of view", "Bring it back into frame or tap the subject again.");
                return;
            }
            if (at != null && at.meters() > mode.farDepth) {
                subject.invalidateQuality();
                showMarker(new Marker(at.screen(), null), time);
                updateStatus("Subject too far away", "Move closer to resume capture.");
                return;
            }
            showMarker(at == null ? new Marker(subject.pendingPoint(), null)
                    : new Marker(at.screen(), subject.quality()), time);
            if (fusion != null && fusion.isFull()) {
                updateStatus("Scan area full", "Finish to save this scan.");
                return;
            }
            if (time - lastAttempt < CAPTURE_INTERVAL) return;
            lastAttempt = time;

            try (Image full = frame.acquireDepthImage16Bits(); Image color = frame.acquireCameraImage()) {
                DepthFrame data = new DepthFrame(frame, full, color);
                if (subject.isSelecting()) {
                    if (!subject.acquire(data, frame, cameraPose, width, height, mode.farDepth)) {
                        updateStatus("Finding subject depth", "Move slightly or tap a visible surface away from its edge.");
                        return;
                    }
                    at = subject.project(frame, cameraPose, width, height);
                    if (at == null) return;
                }
                FocusQuality.Result quality = subject.check(data, frame, at);
                showMarker(new Marker(at.screen(), quality), time);
                if (!reportFocus(quality)) return;
                if (!recording || previousPose != null && !viewpointChanged(previousPose, cameraPose)) return;

                try (Image depth = frame.acquireRawDepthImage16Bits();
                     Image confidence = frame.acquireRawDepthConfidenceImage()) {
                    if (depth.getTimestamp() != rawTimestamp) integrate(frame, cameraPose, data, depth, confidence);
                } catch (NotYetAvailableException waitingForRawDepth) {
                    // A sharp camera view can arrive before a new depth measurement.
                }
            } catch (NotYetAvailableException waitingForView) {
                subject.invalidateQuality();
                updateStatus("Checking subject", "Move slowly and keep the subject well lit.");
            }
        }

        private boolean reportFocus(FocusQuality.Result quality) {
            switch (quality) {
                case NO_SURFACE -> updateStatus("Subject depth lost", "Bring the subject back into view or tap a visible part again.");
                case LOW_DETAIL -> updateStatus("Focus unclear", "Tap a more detailed part of the subject.");
                case SOFT -> updateStatus("Subject looks blurry", "Hold steady and bring the subject toward the center to help autofocus.");
                case SHARP -> updateStatus(recording ? "Capturing sharp views" : "Subject ready",
                        recording ? "Move slowly and keep the marker on the subject." : "Tap Start scan to begin.");
            }
            return quality == FocusQuality.Result.SHARP;
        }

        private void integrate(Frame frame, Pose cameraPose, DepthFrame data, Image depth, Image confidence) {
            if (anchor == null) {
                float[] world;
                if (mode == ScanMode.OBJECT && subjectTracking) {
                    world = subject.translation();
                } else {
                    float[] point = mode == ScanMode.OBJECT
                            ? data.subject(frame, width * .5f, height * .5f, mode.farDepth)
                            : new float[]{0, 0, 0};
                    if (point == null) {
                        updateStatus("Finding the subject", "Keep the reticle on the surface and move to the side.");
                        return;
                    }
                    world = cameraPose.transformPoint(point);
                }
                anchor = session.createAnchor(Pose.makeTranslation(world));
                fusion = new SparseFusion(mode);
            }
            anchor.getPose().inverse().compose(cameraPose).toMatrix(cameraToScan, 0);
            data.integrate(fusion, depth, confidence, cameraToScan, mode.farDepth);
            rawTimestamp = depth.getTimestamp();
            if (fusion.frameUpdates() > 0) {
                previousPose = cameraPose;
                frames++;
            }
            if (subjectTracking) {
                updateStatus("Capturing sharp views", "Move slowly and keep the marker on the subject.");
            } else {
                String hint = mode == ScanMode.OBJECT
                        ? "Circle your subject slowly. Capture different heights."
                        : "Sweep across each surface, then change your angle.";
                updateStatus(fusion.surfaceSamples() > 0 ? "Capturing surfaces" : "Finding depth", hint);
            }
        }

        private void showMarker(Marker marker, long time) {
            if (marker == null && lastMarker == null) return;
            if (marker != null && lastMarker != null && marker.quality() == lastMarker.quality()
                    && time - lastMarkerTime < MARKER_INTERVAL) return;
            lastMarker = marker;
            lastMarkerTime = time;
            markerListener.accept(marker);
        }

        private void drawCloud(Camera camera, long timestamp) {
            if (timestamp - lastCloudUpdate >= 450_000_000L) {
                cloud.upload(fusion.points(22_000), false);
                lastCloudUpdate = timestamp;
            }
            camera.getProjectionMatrix(projection, 0, .04f, 25f);
            camera.getViewMatrix(view, 0);
            anchor.getPose().toMatrix(anchorTransform, 0);
            Matrix.multiplyMM(modelView, 0, view, 0, anchorTransform, 0);
            Matrix.multiplyMM(transform, 0, projection, 0, modelView, 0);
            glEnable(GL_DEPTH_TEST);
            cloud.draw(transform, 2, 4.2f);
        }

        private String trackingHint(Camera camera) {
            return switch (camera.getTrackingFailureReason()) {
                case INSUFFICIENT_LIGHT -> "Move to a brighter area.";
                case EXCESSIVE_MOTION -> "Slow down and hold the phone steady.";
                case INSUFFICIENT_FEATURES -> "Aim at an area with more texture or visible edges.";
                case CAMERA_UNAVAILABLE -> "Free the camera and return to this scan.";
                default -> "Keep the scene in frame and move gently from side to side.";
            };
        }

        private void updateStatus(String title, String hint) {
            int samples = fusion == null ? 0 : fusion.surfaceSamples();
            Status status = new Status(title, hint, frames, samples);
            if (status.equals(lastStatus)) return;
            lastStatus = status;
            listener.accept(status);
        }

        private boolean viewpointChanged(Pose a, Pose b) {
            float dx = a.tx() - b.tx();
            float dy = a.ty() - b.ty();
            float dz = a.tz() - b.tz();
            if (dx * dx + dy * dy + dz * dz >= .00049f) return true;
            float[] qa = a.getRotationQuaternion();
            float[] qb = b.getRotationQuaternion();
            float similarity = qa[0] * qb[0] + qa[1] * qb[1] + qa[2] * qb[2] + qa[3] * qb[3];
            return Math.abs(similarity) < .99965f;
        }
    }

    private static final class CameraFeed {
        private final FloatBuffer vertices = SceneGl.directFloats(8);
        private final FloatBuffer uv = SceneGl.directFloats(8);
        private final int program;
        private final int position;
        private final int coordinates;
        final int texture;
        private boolean ready;

        CameraFeed() {
            vertices.put(new float[]{-1,-1, 1,-1, -1,1, 1,1}).flip();
            int[] textures = new int[1];
            glGenTextures(1, textures, 0);
            texture = textures[0];
            int target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
            glBindTexture(target, texture);
            glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            program = SceneGl.link(
                    "attribute vec2 aPosition;attribute vec2 aUv;varying vec2 vUv;"
                    + "void main(){gl_Position=vec4(aPosition,0,1);vUv=aUv;}",
                    "#extension GL_OES_EGL_image_external : require\nprecision mediump float;"
                    + "uniform samplerExternalOES uTexture;varying vec2 vUv;"
                    + "void main(){gl_FragColor=texture2D(uTexture,vUv);}");
            position = glGetAttribLocation(program, "aPosition");
            coordinates = glGetAttribLocation(program, "aUv");
            glUseProgram(program);
            glUniform1i(glGetUniformLocation(program, "uTexture"), 0);
        }

        void draw(Frame frame) {
            if (!ready || frame.hasDisplayGeometryChanged()) {
                frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                        vertices, Coordinates2d.TEXTURE_NORMALIZED, uv);
                ready = true;
            }
            vertices.position(0);
            uv.position(0);
            glDisable(GL_DEPTH_TEST);
            glDepthMask(false);
            glUseProgram(program);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture);
            glVertexAttribPointer(position, 2, GL_FLOAT, false, 0, vertices);
            glVertexAttribPointer(coordinates, 2, GL_FLOAT, false, 0, uv);
            glEnableVertexAttribArray(position);
            glEnableVertexAttribArray(coordinates);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            glDisableVertexAttribArray(position);
            glDisableVertexAttribArray(coordinates);
            glDepthMask(true);
        }
    }
}
