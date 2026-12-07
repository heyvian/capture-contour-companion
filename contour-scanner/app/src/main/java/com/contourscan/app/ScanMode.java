package com.contourscan.app;

enum ScanMode {
    PHOTO("PC photo scan", "Automatically capture photos for detailed PC reconstruction", 0f, 0f, 0f),
    OBJECT("Object", "Quick depth preview with saved photos for PC processing", 0.006f, 0.39f, 2.4f),
    SPACE("Space", "Rooms, workspaces and larger surfaces", 0.026f, 7.0f, 5.0f);

    final String title;
    final String description;
    final float voxel;
    final float radius;
    final float farDepth;

    ScanMode(String title, String description, float voxel, float radius, float farDepth) {
        this.title = title;
        this.description = description;
        this.voxel = voxel;
        this.radius = radius;
        this.farDepth = farDepth;
    }

    boolean savesPhotos() { return this != SPACE; }
}
