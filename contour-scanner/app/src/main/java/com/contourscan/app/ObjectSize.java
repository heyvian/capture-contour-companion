package com.contourscan.app;

enum ObjectSize {
    HANDHELD("Up to 15 cm · handheld objects", .092f, .004f),
    SMALL("Up to 30 cm · small objects", .17f, .0045f),
    MEDIUM("Up to 70 cm · medium objects", .39f, .006f),
    LARGE("Up to 1.3 m · large objects", .70f, .008f);

    final String label;
    final float radius;
    final float voxel;

    ObjectSize(String label, float radius, float voxel) {
        this.label = label;
        this.radius = radius;
        this.voxel = voxel;
    }
}
