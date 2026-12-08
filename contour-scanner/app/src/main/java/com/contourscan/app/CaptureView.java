package com.contourscan.app;

import android.content.Context;
import android.hardware.camera2.CaptureResult;
import android.media.Image;
import android.opengl.GLES11Ext;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.util.Log;
import com.google.ar.core.Anchor;
import com.google.ar.core.Camera;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.Frame;
import com.google.ar.core.ImageMetadata;
import com.google.ar.core.Plane;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.TrackingState;
import com.google.ar.core.exceptions.CameraNotAvailableException;
import com.google.ar.core.exceptions.MetadataNotFoundException;
import com.google.ar.core.exceptions.NotYetAvailableException;
import java.nio.FloatBuffer;
import java.util.function.Consumer;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import static android.opengl.GLES30.*;

final class CaptureView extends GLSurfaceView {
    record Status(String title, String hint, int frames, int samples, int photos, boolean photoError) {}
    record Marker(SubjectTracker.ScreenPoint point, FocusQuality.Result quality) {}
    record Scan(SparseFusion fusion, PhotoDraft draft) {}

    private final CaptureRenderer renderer;
    private final PhotoRecorder photos;

    CaptureView(Context context, Session session, ScanMode mode, ObjectSize size, PhotoDraft draft,
                Consumer<Status> status,
                Consumer<Marker> marker) {
        super(context);
        setEGLContextClientVersion(3);
        setEGLConfigChooser(8, 8, 8, 0, 24, 0);
        setPreserveEGLContextOnPause(true);
        photos = draft == null ? null : new PhotoRecorder(draft);
        renderer = new CaptureRenderer(session, mode, size, value -> post(() -> status.accept(value)),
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
            if (!enabled) renderer.focus.clear();
            renderer.lastAttempt = 0;
            renderer.focusQuality = null;
            renderer.showMarker(null, 0);
        });
    }

    void selectSubject(float x, float y) {
        queueEvent(() -> {
            var target = new SubjectTracker.ScreenPoint(x, y);
            if (renderer.object != null && renderer.anchor == null) {
                renderer.object.select(target);
                renderer.appearance = null;
            } else if (renderer.subjectTracking) {
                renderer.focus.select(target);
            }
            renderer.lastAttempt = 0;
            renderer.focusQuality = null;
        });
    }

    void take(Consumer<Scan> callback) {
        queueEvent(() -> {
            renderer.recording = false;
            SparseFusion fusion = renderer.fusion;
            if (photos == null) post(() -> callback.accept(new Scan(fusion, null)));
            else photos.flush(draft -> post(() -> callback.accept(new Scan(fusion, draft))));
        });
    }

    void closePhotos(boolean discard) {
        if (photos != null) photos.close(discard);
    }

    private final class CaptureRenderer implements Renderer {
        private static final long CAPTURE_INTERVAL = 160_000_000L;
        private static final long MARKER_INTERVAL = 33_000_000L;
        private final Session session;
        private final ScanMode mode;
        private final ObjectSize objectSize;
        private final Consumer<Status> listener;
        private final Consumer<Marker> markerListener;
        private final SubjectTracker object;
        private final SubjectTracker focus;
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
        private float floor = Float.NEGATIVE_INFINITY;
        private boolean trackedSupport;
        private SparseFusion fusion;
        private SubjectAppearance appearance;
        private boolean recording;
        private boolean textureBound;
        private boolean dimensionsChanged;
        private boolean failed;
        private boolean subjectTracking;
        private FocusQuality.Result focusQuality;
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

        CaptureRenderer(Session session, ScanMode mode, ObjectSize size, Consumer<Status> listener,
                        Consumer<Marker> markerListener) {
            this.session = session;
            this.mode = mode;
            objectSize = size;
            this.listener = listener;
            this.markerListener = markerListener;
            object = mode == ScanMode.OBJECT ? new SubjectTracker(session) : null;
            focus = new SubjectTracker(session);
            subjectTracking = mode != ScanMode.SPACE;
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
                    focusQuality = null;
                    showMarker(null, frame.getTimestamp());
                    updateStatus("Tracking paused", trackingHint(camera));
                    return;
                }
                Pose pose = camera.getPose();
                if (mode == ScanMode.PHOTO) capturePhotos(frame, pose);
                else captureDepth(frame, pose);
                if (lastStatus != null) updateStatus(lastStatus.title(), lastStatus.hint());
                if (anchor != null) drawCloud(camera, frame.getTimestamp());
            } catch (CameraNotAvailableException | RuntimeException error) {
                Log.e("Contour", "Capture session stopped", error);
                failed = true;
                showMarker(null, 0);
                updateStatus("Camera session interrupted", frames > 0 || photos != null && photos.count() > 0
                        ? "Finish to keep what you captured."
                        : "Go back and start a new scan.");
            }
        }

        private void capturePhotos(Frame frame, Pose pose) {
            long time = frame.getTimestamp();
            if (photos.storageFailed()) {
                updateStatus("Photo saving stopped", "Check storage. Earlier photos are saved.");
                return;
            }
            if (photos.count() >= PhotoRecorder.CAPTURE_LIMIT) {
                updateStatus("Photo set complete", "Review the photos and send them to a paired PC.");
                return;
            }

            SubjectTracker.Projection at = null;
            if (subjectTracking) {
                if (focus.isSelecting()) focus.acquirePhotoTarget(frame, width, height);
                at = focus.project(frame, pose, width, height);
                if (!hasFocusView(focus, at, time)) return;
                showMarker(new Marker(at.screen(), focusQuality), time);
                if (pauseForAutofocus(frame, at)) return;
            }
            if (!recording) {
                updateStatus("Ready to capture photos", subjectTracking
                        ? "Tap Start scan, then keep the selected area in frame."
                        : "Keep a still subject centered as you move around it.");
                return;
            }
            if (photos.wantsFrame(time, pose)) {
                try (Image color = frame.acquireCameraImage()) {
                    focusQuality = savePhoto(frame, pose, color, at, null);
                    if (at != null) showMarker(new Marker(at.screen(), focusQuality), time);
                } catch (NotYetAvailableException waitingForPhoto) {
                    return;
                }
            }
            if (photos.movingTooFast()) {
                updateStatus("Move more slowly", "Hold the phone steady for sharper photos.");
            } else if (subjectTracking && focusQuality == FocusQuality.Result.SOFT) {
                updateStatus("Subject looks blurry", "Hold steady or center the marker to help autofocus.");
            } else {
                updateStatus("Capturing photos automatically", photos.count() < PcClient.MIN_PHOTOS
                        ? "Move sideways. Capture at least 12 photos."
                        : "Cover the remaining sides, then review and send to PC.");
            }
        }

        private void captureDepth(Frame frame, Pose pose) {
            long time = frame.getTimestamp();
            SubjectTracker target = object != null && !focus.hasSelection() ? object : focus;
            if (object != null && !object.hasSelection()) {
                updateStatus("Tap your subject", "Tap inside the object's outline to set the scan area.");
                return;
            }
            if (object == null && !subjectTracking && !recording) {
                updateStatus("Ready to scan", "Tap a surface to track it, or start a room sweep.");
                return;
            }
            SubjectTracker.Projection objectView = object == null ? null : object.project(frame, pose, width, height);
            if (object != null && !object.isSelecting() && (objectView == null || objectView.meters() > mode.farDepth)) {
                showMarker(null, time);
                updateStatus("Object outside the scan view", "Bring the original object back into view or move closer.");
                return;
            }

            SubjectTracker.Projection at = target == object ? objectView : target.project(frame, pose, width, height);
            if (subjectTracking) {
                if (!target.isSelecting() && !hasFocusView(target, at, time)) return;
                if (at != null && at.meters() > mode.farDepth) {
                    showMarker(new Marker(at.screen(), null), time);
                    updateStatus("Subject too far away", "Move closer or tap a nearer surface.");
                    return;
                }
            }
            if (target.isSelecting()) showMarker(new Marker(target.pendingPoint(), null), time);
            else if (at != null) showMarker(new Marker(at.screen(), focusQuality), time);

            if (fusion != null && fusion.isFull()) {
                updateStatus("Scan area full", "Finish to save this scan.");
                return;
            }
            if (time - lastAttempt < CAPTURE_INTERVAL) return;
            lastAttempt = time;
            boolean newView = previousPose == null || viewpointChanged(previousPose, pose);
            if (object == null && !subjectTracking && !newView) return;

            try (Image full = frame.acquireDepthImage16Bits(); Image color = frame.acquireCameraImage()) {
                DepthFrame data = new DepthFrame(frame, full, color);
                if (object != null && object.isSelecting()) {
                    if (!object.acquire(data, frame, pose, width, height, mode.farDepth)) {
                        updateStatus("Finding object depth", "Move slightly or tap a surface away from its edge.");
                        return;
                    }
                    objectView = object.project(frame, pose, width, height);
                    if (objectView == null) return;
                }
                if (subjectTracking && target == focus && focus.isSelecting()) {
                    if (!focus.acquire(data, frame, pose, width, height, mode.farDepth)) {
                        updateStatus("Finding focus area", "Move slightly or tap a visible surface with more detail.");
                        return;
                    }
                    at = focus.project(frame, pose, width, height);
                } else if (target == object) {
                    at = objectView;
                }
                if (subjectTracking && !checkDepthFocus(frame, data, target, at)) return;
                if (object != null && appearance == null) {
                    appearance = data.appearance(objectView.u(), objectView.v(), objectView.meters());
                    if (appearance == null) {
                        updateStatus("Finding the selected surface", "Hold steady or tap farther from the subject's edge.");
                        return;
                    }
                }
                if (!recording) {
                    updateStatus("Subject ready", "Tap Start scan to begin.");
                    return;
                }
                if (photos != null && photos.wantsFrame(time, pose)) {
                    savePhoto(frame, pose, color, subjectTracking ? at : objectView, focusQuality);
                }
                if (!newView) return;
                try (Image depth = frame.acquireRawDepthImage16Bits();
                     Image confidence = frame.acquireRawDepthConfidenceImage()) {
                    if (depth.getTimestamp() != rawTimestamp) integrate(pose, data, depth, confidence, objectView);
                } catch (NotYetAvailableException waitingForRawDepth) {
                    // A sharp color image can arrive before a new depth measurement.
                }
            } catch (NotYetAvailableException waitingForView) {
                focusQuality = null;
                if (frames == 0 || subjectTracking) {
                    updateStatus("Finding depth", "Move slightly and keep the scene well lit.");
                }
            }
        }

        private boolean checkDepthFocus(Frame frame, DepthFrame data, SubjectTracker target,
                                        SubjectTracker.Projection at) {
            long time = frame.getTimestamp();
            if (!hasFocusView(target, at, time) || pauseForAutofocus(frame, at)) return false;
            focusQuality = data.checkFocus(frame, at.u(), at.v(), at.meters());
            showMarker(new Marker(at.screen(), focusQuality), time);
            if (focusQuality == FocusQuality.Result.NO_SURFACE) {
                updateStatus("Selected surface is hidden", "Bring it back into view or tap a visible part.");
                return false;
            }
            if (focusQuality == FocusQuality.Result.SOFT) {
                updateStatus("Subject looks blurry", "Hold steady or center the marker to help autofocus.");
                return false;
            }
            return true;
        }

        private boolean hasFocusView(SubjectTracker target, SubjectTracker.Projection at, long time) {
            if (at != null) return true;
            focusQuality = null;
            showMarker(target.isSelecting() ? new Marker(target.pendingPoint(), null) : null, time);
            if (target.isSelecting()) {
                updateStatus("Finding focus area", "Move slightly or tap a surface with more detail.");
            } else if (!target.hasSelection()) {
                updateStatus("Tap an area to track", "Choose a detail on the subject or surface.");
            } else {
                updateStatus("Selected area out of view", "Bring it back into view or tap a visible part.");
            }
            return false;
        }

        private boolean pauseForAutofocus(Frame frame, SubjectTracker.Projection at) {
            try {
                int state = frame.getImageMetadata().getInt(ImageMetadata.CONTROL_AF_STATE);
                if (state != CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN
                        && state != CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN) return false;
            } catch (MetadataNotFoundException | NotYetAvailableException unavailable) {
                // Some cameras do not report autofocus state. Keep using image sharpness.
                return false;
            }
            focusQuality = null;
            showMarker(new Marker(at.screen(), null), frame.getTimestamp());
            updateStatus("Autofocus adjusting", "Hold the phone steady for a moment.");
            return true;
        }

        private FocusQuality.Result savePhoto(Frame frame, Pose pose, Image color, SubjectTracker.Projection at,
                                              FocusQuality.Result checked) {
            int x = color.getWidth() / 2;
            int y = color.getHeight() / 2;
            if (at != null) {
                float[] pixel = new float[2];
                frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED, new float[]{at.u(), at.v()},
                        Coordinates2d.IMAGE_PIXELS, pixel);
                x = Math.round(pixel[0]);
                y = Math.round(pixel[1]);
            }
            return photos.save(color, pose, frame.getTimestamp(), x, y, at != null, checked);
        }

        private void integrate(Pose cameraPose, DepthFrame data, Image depth, Image confidence,
                               SubjectTracker.Projection selected) {
            if (anchor == null && !anchorScan(cameraPose)) return;
            anchor.getPose().inverse().compose(cameraPose).toMatrix(cameraToScan, 0);
            ForegroundMask mask = null;
            if (mode == ScanMode.OBJECT) {
                float[] tap = object.translation();
                findSupportPlane(tap, data);
                mask = data.foreground(cameraToScan, selected, tap[1] - anchor.getPose().ty(),
                        objectSize.radius, floor, mode.farDepth, appearance);
            }
            data.integrate(fusion, depth, confidence, cameraToScan, mode.farDepth, mask);
            rawTimestamp = depth.getTimestamp();
            if (fusion.frameUpdates() > 0) {
                previousPose = cameraPose;
                frames++;
            }
            if (mode == ScanMode.OBJECT && fusion.frameUpdates() == 0) {
                updateStatus("Finding foreground", "Keep the subject inside the frame and move to see another side.");
            } else if (subjectTracking) {
                updateStatus("Capturing sharp views", "Move slowly and keep the marker on the subject.");
            } else {
                String hint = mode == ScanMode.OBJECT
                        ? "Circle your subject slowly. Capture different heights."
                        : "Sweep across each surface, then change your angle.";
                updateStatus(fusion.surfaceSamples() > 0 ? "Capturing surfaces" : "Finding depth", hint);
            }
        }

        private boolean anchorScan(Pose pose) {
            if (mode == ScanMode.SPACE) {
                anchor = session.createAnchor(Pose.makeTranslation(pose.getTranslation()));
                fusion = new SparseFusion(mode);
                return true;
            }

            float[] center = ObjectDepth.captureCenter(object.translation(), pose.getTranslation(), objectSize.radius);
            anchor = session.createAnchor(Pose.makeTranslation(center));
            fusion = new SparseFusion(objectSize.voxel, objectSize.radius, true);
            return true;
        }

        private void findSupportPlane(float[] tap, DepthFrame data) {
            if (trackedSupport) return;
            Pose center = anchor.getPose();
            float candidate = Float.NEGATIVE_INFINITY;
            for (Plane plane : session.getAllTrackables(Plane.class)) {
                if (plane.getTrackingState() != TrackingState.TRACKING || plane.getSubsumedBy() != null
                        || plane.getType() != Plane.Type.HORIZONTAL_UPWARD_FACING) continue;
                float y = plane.getCenterPose().ty();
                if (!ObjectDepth.plausibleSupport(tap[1] - y, objectSize.radius)) continue;
                if (plane.isPoseInPolygon(Pose.makeTranslation(tap[0], y, tap[2]))
                        || plane.isPoseInPolygon(Pose.makeTranslation(center.tx(), y, center.tz()))) {
                    candidate = Math.max(candidate, y - center.ty());
                }
            }
            if (Float.isFinite(candidate)) {
                trackedSupport = true;
            } else if (!Float.isFinite(floor)) {
                candidate = data.supportHeight(cameraToScan, tap[1] - center.ty(), objectSize.radius);
            }
            if (!Float.isFinite(candidate)) return;
            floor = Math.max(floor, candidate + ObjectDepth.SUPPORT_CLEARANCE);
            fusion.cutFloor(floor);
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
            Status status = new Status(title, hint, frames, samples, photos == null ? 0 : photos.count(),
                    photos != null && photos.storageFailed());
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
