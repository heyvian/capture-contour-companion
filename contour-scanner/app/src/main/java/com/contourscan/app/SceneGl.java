package com.contourscan.app;

import static android.opengl.GLES30.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

final class SceneGl {
    static final class Geometry {
        private static final int STRIDE = 9 * Float.BYTES;
        private final int program;
        private final int mvp;
        private final int pointSize;
        private final int kind;
        private final int position;
        private final int color;
        private final int normal;
        private final int vertexBuffer;
        private final int indexBuffer;
        private int vertices;
        private int indices;

        Geometry() {
            program = link(
                    "uniform mat4 uMvp; uniform float uPointSize; attribute vec3 aPosition;"
                    + "attribute vec3 aColor; attribute vec3 aNormal; varying vec3 vColor;"
                    + "varying vec3 vNormal;"
                    + "void main(){gl_Position=uMvp*vec4(aPosition,1.0);gl_PointSize=uPointSize;"
                    + "vColor=aColor;vNormal=aNormal;}",
                    "precision mediump float; uniform int uKind; varying vec3 vColor;"
                    + "varying vec3 vNormal; void main(){"
                    + "if(uKind==1||uKind==2){vec2 p=gl_PointCoord-0.5;"
                    + "if(dot(p,p)>0.25)discard;}"
                    + "vec3 light=normalize(vec3(-0.38,0.87,0.34));"
                    + "float shading=1.0;"
                    + "if(uKind==0){shading=0.53+0.47*abs(dot(normalize(vNormal),light));}"
                    + "vec3 color=uKind==2?mix(vColor,vec3(0.59,0.98,0.66),0.80):vColor;"
                    + "gl_FragColor=vec4(color*shading,1.0);}");
            mvp = glGetUniformLocation(program, "uMvp");
            pointSize = glGetUniformLocation(program, "uPointSize");
            kind = glGetUniformLocation(program, "uKind");
            position = glGetAttribLocation(program, "aPosition");
            color = glGetAttribLocation(program, "aColor");
            normal = glGetAttribLocation(program, "aNormal");
            int[] buffers = new int[2];
            glGenBuffers(2, buffers, 0);
            vertexBuffer = buffers[0];
            indexBuffer = buffers[1];
        }

        void upload(MeshData mesh, boolean lines) {
            vertices = mesh.vertices();
            indices = mesh.triangles.length;
            FloatBuffer data = directFloats(vertices * 9);
            float[] normals = mesh.faces() == 0 || lines ? null : mesh.normals();
            for (int i = 0; i < vertices; i++) {
                int vertex = i * 3;
                data.put(mesh.positions, vertex, 3);
                int rgb = mesh.colors[i];
                data.put((rgb >> 16 & 255) / 255f).put((rgb >> 8 & 255) / 255f)
                        .put((rgb & 255) / 255f);
                if (normals == null) data.put(0f).put(1f).put(0f);
                else data.put(normals, vertex, 3);
            }
            data.flip();
            glBindBuffer(GL_ARRAY_BUFFER, vertexBuffer);
            glBufferData(GL_ARRAY_BUFFER, vertices * STRIDE, data, GL_DYNAMIC_DRAW);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            if (indices > 0) {
                var elements = ByteBuffer.allocateDirect(indices * Integer.BYTES)
                        .order(ByteOrder.nativeOrder()).asIntBuffer();
                elements.put(mesh.triangles).flip();
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, indexBuffer);
                glBufferData(GL_ELEMENT_ARRAY_BUFFER, indices * Integer.BYTES, elements, GL_STATIC_DRAW);
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);
            }
        }

        void draw(float[] transform, int style, float pixels) {
            if (vertices == 0) return;
            glUseProgram(program);
            glUniformMatrix4fv(mvp, 1, false, transform, 0);
            glUniform1f(pointSize, pixels);
            glUniform1i(kind, style);
            glBindBuffer(GL_ARRAY_BUFFER, vertexBuffer);
            attribute(position, 0);
            attribute(color, 3 * Float.BYTES);
            attribute(normal, 6 * Float.BYTES);
            if (style == 3) {
                glDrawArrays(GL_LINES, 0, vertices);
            } else if (indices == 0) {
                glDrawArrays(GL_POINTS, 0, vertices);
            } else {
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, indexBuffer);
                glDrawElements(GL_TRIANGLES, indices, GL_UNSIGNED_INT, 0);
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);
            }
            glDisableVertexAttribArray(position);
            glDisableVertexAttribArray(color);
            glDisableVertexAttribArray(normal);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
        }

        private static void attribute(int location, int offset) {
            glEnableVertexAttribArray(location);
            glVertexAttribPointer(location, 3, GL_FLOAT, false, STRIDE, offset);
        }
    }

    static FloatBuffer directFloats(int count) {
        return ByteBuffer.allocateDirect(count * Float.BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    static int link(String vertex, String fragment) {
        int vs = shader(GL_VERTEX_SHADER, vertex);
        int fs = shader(GL_FRAGMENT_SHADER, fragment);
        int program = glCreateProgram();
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        glLinkProgram(program);
        glDeleteShader(vs);
        glDeleteShader(fs);
        int[] result = new int[1];
        glGetProgramiv(program, GL_LINK_STATUS, result, 0);
        if (result[0] == 0) throw new IllegalStateException(glGetProgramInfoLog(program));
        return program;
    }

    private static int shader(int type, String source) {
        int shader = glCreateShader(type);
        glShaderSource(shader, source);
        glCompileShader(shader);
        int[] result = new int[1];
        glGetShaderiv(shader, GL_COMPILE_STATUS, result, 0);
        if (result[0] == 0) throw new IllegalStateException(glGetShaderInfoLog(shader));
        return shader;
    }
}
