package bluemapbta.exporter.export;

import net.minecraft.client.render.renderer.DrawMode;
import net.minecraft.client.render.tessellator.RenderBuffer;
import net.minecraft.client.render.tessellator.TessellatorGeneral;

import java.util.ArrayList;
import java.util.List;

/**
 * A tessellator that draws nothing and records every vertex (position, texture UV, colour, normal) instead.
 * Block renderers draw into whatever tessellator they are given, so this captures what a block looks like
 * without touching OpenGL.
 */
public final class RecordingTessellator implements TessellatorGeneral {

	public record Vertex(double x, double y, double z, double u, double v, int color, int shade,
						 float nx, float ny, float nz, boolean hasNormal) {}

	private final List<Vertex> vertices = new ArrayList<>();
	private DrawMode mode = DrawMode.QUADS;
	private double tx, ty, tz;
	private double u, v;
	private int color = 0xFFFFFFFF;
	private boolean colorLocked;
	private int shade = -1;
	private float nx, ny, nz;
	private boolean hasNormal;

	public void reset() {
		vertices.clear();
		mode = DrawMode.QUADS;
		tx = ty = tz = 0;
		u = v = 0;
		color = 0xFFFFFFFF;
		colorLocked = false;
		shade = -1;
		hasNormal = false;
	}

	public List<Vertex> vertices() {
		return vertices;
	}

	public DrawMode mode() {
		return mode;
	}

	@Override
	public void startDrawing(DrawMode mode) {
		this.mode = mode;
	}

	@Override
	public void addVertex(double x, double y, double z) {
		vertices.add(new Vertex(x + tx, y + ty, z + tz, u, v, color, shade, nx, ny, nz, hasNormal));
	}

	@Override
	public void setTranslation(double x, double y, double z) {
		tx = x;
		ty = y;
		tz = z;
	}

	@Override
	public void offsetTranslation(double x, double y, double z) {
		tx += x;
		ty += y;
		tz += z;
	}

	@Override
	public void draw() {}

	@Override
	public RenderBuffer record(int a, int b) {
		return null;
	}

	@Override
	public void setColor1i(int color) {
		if (!colorLocked) this.color = color;
	}

	@Override
	public void lockColor() {
		colorLocked = true;
	}

	@Override
	public void setTextureUV(double u, double v) {
		this.u = u;
		this.v = v;
	}

	@Override
	public void setLightmapCoord1i(int coord) {}

	@Override
	public void setNormal(float x, float y, float z) {
		nx = x;
		ny = y;
		nz = z;
		hasNormal = true;
	}

	@Override
	public void setShade1i(int shade) {
		this.shade = shade;
	}

}
