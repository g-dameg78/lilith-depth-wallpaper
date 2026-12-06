import Clutter from 'gi://Clutter';
import Cogl from 'gi://Cogl';
import GdkPixbuf from 'gi://GdkPixbuf';
import GObject from 'gi://GObject';

// 8-tap iterative Parallax Occlusion shader reading RG8-packed 16-bit depth
// from a sibling depth/<name>.depth_rg8.png sidecar (near = white, far = black).
const FRAG_DECL = `
uniform sampler2D u_depth_tex;
uniform vec2 u_camera;
uniform float u_strength;
uniform float u_focus;
`;

const FRAG_CODE = `
vec2 uv = cogl_tex_coord_in[0].st;
float overscan = 1.0 + u_strength * 2.0;
vec2 base_uv = (uv - 0.5) / overscan + 0.5;
vec2 ray = u_camera * vec2(1.0, -1.0) * u_strength * 1.25;

vec2 d_rg = texture2D(u_depth_tex, clamp(base_uv, 0.001, 0.999)).rg;
float best_d = d_rg.r + d_rg.g / 255.0;

for (int i = 0; i < 8; i++) {
    float layer_d = 1.0 - float(i) / 7.0;
    vec2 test_uv = clamp(base_uv + ray * (layer_d - u_focus), 0.001, 0.999);
    vec2 t_rg = texture2D(u_depth_tex, test_uv).rg;
    float sd = t_rg.r + t_rg.g / 255.0;
    if (sd >= layer_d) {
        best_d = sd;
        break;
    }
}
vec2 final_uv = clamp(base_uv + ray * (best_d - u_focus), 0.001, 0.999);
cogl_color_out = texture2D(cogl_sampler, final_uv) * cogl_color_in;
`;

export const DepthParallaxEffect = GObject.registerClass(
class DepthParallaxEffect extends Clutter.ShaderEffect {
    _init(depthPath, strength = 0.024, focus = 0.54) {
        super._init({ shader_type: Clutter.ShaderType.FRAGMENT_SHADER });
        this._strength = strength;
        this._focus = focus;
        this._camX = 0.0;
        this._camY = 0.0;
        this._depthTex = null;

        this.set_shader_source(
            `${FRAG_DECL}\nvoid main() {\n${FRAG_CODE}\n}\n`
        );
        this.loadDepthTexture(depthPath);
    }

    loadDepthTexture(depthPath) {
        try {
            const pixbuf = GdkPixbuf.Pixbuf.new_from_file(depthPath);
            const hasAlpha = pixbuf.get_has_alpha();
            const fmt = hasAlpha ? Cogl.PixelFormat.RGBA_8888 : Cogl.PixelFormat.RGB_888;
            const ctx = global.stage.get_context().get_backend().get_cogl_context();
            this._depthTex = Cogl.Texture2D.new_from_data(
                ctx,
                pixbuf.get_width(),
                pixbuf.get_height(),
                fmt,
                pixbuf.get_rowstride(),
                pixbuf.get_pixels()
            );
            this.queue_repaint();
            return true;
        } catch (e) {
            console.warn(`[lilith-depth-wallpaper] Failed to load depth map ${depthPath}: ${e}`);
            this._depthTex = null;
            return false;
        }
    }

    setCamera(x, y, strength, focus) {
        this._camX = x;
        this._camY = y;
        this._strength = strength;
        this._focus = focus;
        this.set_uniform_value('u_camera', [this._camX, this._camY]);
        this.set_uniform_value('u_strength', this._strength);
        this.set_uniform_value('u_focus', this._focus);
        this.queue_repaint();
    }

    vfunc_paint_target(node, paintContext) {
        if (this._depthTex) {
            const pipeline = this.get_pipeline();
            if (pipeline) {
                pipeline.set_layer_texture(1, this._depthTex);
                pipeline.set_layer_wrap_mode(1, Cogl.PipelineWrapMode.CLAMP_TO_EDGE);
                this.set_uniform_value('u_depth_tex', 1);
            }
        }
        this.set_uniform_value('u_camera', [this._camX, this._camY]);
        this.set_uniform_value('u_strength', this._strength);
        this.set_uniform_value('u_focus', this._focus);
        super.vfunc_paint_target(node, paintContext);
    }
});
