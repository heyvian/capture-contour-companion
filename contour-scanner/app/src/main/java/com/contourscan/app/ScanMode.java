package com.contourscan.app;

enum ScanMode {
    PHOTO("PC photo scan", "Capture photos for a detailed model on your PC.", R.drawable.ic_scan_camera, 0f, 0f, 0f),
    OBJECT("Object", "Make a depth preview on your phone and save its photos.", R.drawable.ic_scan_object, .006f, .39f, 2.4f),
    SPACE("Space", "Scan a room or larger area on your phone.", R.drawable.ic_scan_space, .026f, 7f, 5f);

    final String title;
    final String description;
    final int icon;
    final float voxel;
    final float radius;
    final float farDepth;

    ScanMode(String title, String description, int icon, float voxel, float radius, float farDepth) {
        this.title = title;
        this.description = description;
        this.icon = icon;
        this.voxel = voxel;
        this.radius = radius;
        this.farDepth = farDepth;
    }

    boolean savesPhotos() { return this != SPACE; }
}
