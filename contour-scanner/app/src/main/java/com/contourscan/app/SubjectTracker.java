package com.contourscan.app;

import com.google.ar.core.Anchor;
import com.google.ar.core.CameraIntrinsics;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.DepthPoint;
import com.google.ar.core.Frame;
import com.google.ar.core.HitResult;
import com.google.ar.core.Point;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.TrackingState;

/** A world-space target on a stationary subject, owned by the renderer thread. */
final class SubjectTracker {
    record ScreenPoint(float x, float y) {}

    record Projection(float u, float v, float meters, ScreenPoint screen) {}

    private final Session session;
    private Anchor anchor;
    private ScreenPoint pending;
    private FocusQuality.Result quality;

    SubjectTracker(Session session) {
        this.session = session;
    }

    void select(ScreenPoint point) {
        clear();
        pending = point;
    }

    void clear() {
        if (anchor != null) anchor.detach();
        anchor = null;
        pending = null;
        quality = null;
    }

    boolean hasSelection() {
        return anchor != null || pending != null;
    }

    boolean isSelecting() {
        return pending != null;
    }

    ScreenPoint pendingPoint() {
        return pending;
    }

    boolean acquire(DepthFrame data, Frame frame, Pose cameraPose, int width, int height, float maxDepth) {
        if (pending == null) return anchor != null;
        float[] point = data.tappedSubject(frame, pending.x() * width, pending.y() * height, maxDepth);
        if (point == null) return false;
        float[] world = cameraPose.transformPoint(point);
        anchor = session.createAnchor(Pose.makeTranslation(world));
        pending = null;
        return true;
    }

    boolean acquirePhotoTarget(Frame frame, int width, int height) {
        if (pending == null) return anchor != null;
        HitResult feature = null;
        for (HitResult hit : frame.hitTest(pending.x() * width, pending.y() * height)) {
            if (hit.getDistance() < .15f || hit.getTrackable().getTrackingState() != TrackingState.TRACKING) continue;
            if (hit.getTrackable() instanceof DepthPoint) {
                anchor = hit.createAnchor();
                pending = null;
                return true;
            }
            if (feature == null && hit.getTrackable() instanceof Point) feature = hit;
        }
        if (feature == null) return false;
        anchor = feature.createAnchor();
        pending = null;
        return true;
    }

    float[] translation() {
        return anchor.getPose().getTranslation();
    }

    Projection project(Frame frame, Pose cameraPose, int width, int height) {
        if (anchor == null || anchor.getTrackingState() != TrackingState.TRACKING
                || width <= 0 || height <= 0) return null;
        float[] local = cameraPose.inverse().transformPoint(anchor.getPose().getTranslation());
        float meters = -local[2];
        if (meters <= .15f) return null;

        CameraIntrinsics intrinsics = frame.getCamera().getTextureIntrinsics();
        float[] focal = intrinsics.getFocalLength();
        float[] principal = intrinsics.getPrincipalPoint();
        int[] size = intrinsics.getImageDimensions();
        float u = (principal[0] + focal[0] * local[0] / meters) / size[0];
        float v = (principal[1] - focal[1] * local[1] / meters) / size[1];
        if (u <= 0 || u >= 1 || v <= 0 || v >= 1) return null;
        float[] view = new float[2];
        frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED, new float[]{u, v},
                Coordinates2d.VIEW, view);
        float x = view[0] / width;
        float y = view[1] / height;
        if (x < .025f || x > .975f || y < .025f || y > .975f) return null;
        return new Projection(u, v, meters, new ScreenPoint(x, y));
    }

    FocusQuality.Result check(DepthFrame depth, Frame frame, Projection at) {
        quality = depth.checkFocus(frame, at.u(), at.v(), at.meters());
        return quality;
    }

    FocusQuality.Result quality() {
        return quality;
    }

    void invalidateQuality() {
        quality = null;
    }
}
