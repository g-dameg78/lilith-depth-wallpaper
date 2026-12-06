import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import { Extension } from 'resource:///org/gnome/shell/extensions/extension.js';
import { DepthParallaxEffect } from './depthEffect.js';

const EFFECT_NAME = 'lilith-depth-parallax';
const BG_SCHEMA = 'org.gnome.desktop.background';
const IFACE_SCHEMA = 'org.gnome.desktop.interface';

export default class LilithDepthWallpaperExtension extends Extension {
    enable() {
        this._bgSettings = new Gio.Settings({ schema_id: BG_SCHEMA });
        this._ifaceSettings = new Gio.Settings({ schema_id: IFACE_SCHEMA });
        this._effects = new Map();
        this._camX = 0.0;
        this._camY = 0.0;
        this._t0 = GLib.get_monotonic_time();

        this._bgChangedId = this._bgSettings.connect('changed', () => this._refreshAll());
        this._ifaceChangedId = this._ifaceSettings.connect('changed::color-scheme', () => this._refreshAll());
        this._monitorsChangedId = Main.layoutManager.connect('monitors-changed', () => this._refreshAll());

        this._refreshAll();
        this._tickId = GLib.timeout_add(GLib.PRIORITY_DEFAULT_IDLE, 33, () => {
            this._tick();
            return GLib.SOURCE_CONTINUE;
        });
    }

    disable() {
        if (this._tickId) {
            GLib.source_remove(this._tickId);
            this._tickId = 0;
        }
        if (this._bgChangedId) {
            this._bgSettings.disconnect(this._bgChangedId);
            this._bgChangedId = 0;
        }
        if (this._ifaceChangedId) {
            this._ifaceSettings.disconnect(this._ifaceChangedId);
            this._ifaceChangedId = 0;
        }
        if (this._monitorsChangedId) {
            Main.layoutManager.disconnect(this._monitorsChangedId);
            this._monitorsChangedId = 0;
        }
        this._clearEffects();
        this._bgSettings = null;
        this._ifaceSettings = null;
    }

    _resolveActiveWallpaperPath() {
        const dark = this._ifaceSettings.get_string('color-scheme') === 'prefer-dark';
        const key = dark ? 'picture-uri-dark' : 'picture-uri';
        const uri = this._bgSettings.get_string(key) || this._bgSettings.get_string('picture-uri');
        if (!uri) return null;
        try {
            return Gio.File.new_for_uri(uri).get_path();
        } catch (_e) {
            return uri.startsWith('file://') ? uri.slice(7) : uri;
        }
    }

    _resolveSidecar(wallPath) {
        if (!wallPath) return null;
        const file = Gio.File.new_for_path(wallPath);
        const dir = file.get_parent()?.get_path();
        const base = file.get_basename();
        if (!dir || !base) return null;
        const dot = base.lastIndexOf('.');
        const stem = dot > 0 ? base.slice(0, dot) : base;

        const rg8 = GLib.build_filenamev([dir, 'depth', `${stem}.depth_rg8.png`]);
        const depth16 = GLib.build_filenamev([dir, 'depth', `${stem}.depth.png`]);
        const depthPath = GLib.file_test(rg8, GLib.FileTest.IS_REGULAR)
            ? rg8
            : (GLib.file_test(depth16, GLib.FileTest.IS_REGULAR) ? depth16 : null);
        if (!depthPath) return null;

        let strength = 0.024;
        let focus = 0.54;
        const metaPath = GLib.build_filenamev([dir, `${stem}.parallax.json`]);
        if (GLib.file_test(metaPath, GLib.FileTest.IS_REGULAR)) {
            try {
                const [, bytes] = GLib.file_get_contents(metaPath);
                const meta = JSON.parse(new TextDecoder().decode(bytes));
                if (typeof meta.strength === 'number') strength = meta.strength;
                if (typeof meta.focus === 'number') focus = meta.focus;
            } catch (_e) {}
        }
        return { depthPath, strength, focus };
    }

    _clearEffects() {
        for (const [actor] of this._effects) {
            try {
                actor.remove_effect_by_name(EFFECT_NAME);
            } catch (_e) {}
        }
        this._effects.clear();
    }

    _refreshAll() {
        this._clearEffects();
        const wallPath = this._resolveActiveWallpaperPath();
        const sidecar = this._resolveSidecar(wallPath);
        if (!sidecar) return;

        const bgGroup = Main.layoutManager._backgroundGroup;
        if (!bgGroup) return;
        for (const child of bgGroup.get_children()) {
            const eff = new DepthParallaxEffect(sidecar.depthPath, sidecar.strength, sidecar.focus);
            child.add_effect_with_name(EFFECT_NAME, eff);
            this._effects.set(child, { eff, strength: sidecar.strength, focus: sidecar.focus });
        }
    }

    _tick() {
        if (this._effects.size === 0) return;
        const [px, py] = global.get_pointer();
        const sw = Math.max(1, global.stage.width);
        const sh = Math.max(1, global.stage.height);
        const nx = (px / sw) * 2.0 - 1.0;
        const ny = (py / sh) * 2.0 - 1.0;

        const sec = (GLib.get_monotonic_time() - this._t0) * 1e-6 * 0.4;
        const dx = Math.sin(sec * 0.72) * 0.35;
        const dy = Math.sin(sec * 1.12 + 0.7) * 0.22;

        const tx = nx * 0.70 + dx * 0.30;
        const ty = ny * 0.70 + dy * 0.30;
        this._camX += (tx - this._camX) * 0.10;
        this._camY += (ty - this._camY) * 0.10;

        for (const [, entry] of this._effects) {
            entry.eff.setCamera(this._camX, this._camY, entry.strength, entry.focus);
        }
    }
}
