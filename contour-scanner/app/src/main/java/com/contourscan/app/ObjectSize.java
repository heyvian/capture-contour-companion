package com.contourscan.app;

enum ObjectSize {
    HANDHELD("Up to 15 cm", "Handheld objects", .092f, .004f),
    SMALL("Up to 30 cm", "Small objects", .17f, .0045f),
    MEDIUM("Up to 70 cm", "Medium objects", .39f, .006f),
    LARGE("Up to 1.3 m", "Large objects", .70f, .008f);

    final String width;
    final String description;
    final float radius;
    final float voxel;

    ObjectSize(String width, String description, float radius, float voxel) {
        this.width = width;
        this.description = description;
        this.radius = radius;
        this.voxel = voxel;
    }
}
