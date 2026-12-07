package com.contourscan.app;

enum ScanMode {
    OBJECT("Object", "Furniture, sculptures and other textured objects", 0.010f, 0.7f, 2.4f),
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
}
