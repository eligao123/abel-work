package org.mobileagent.v2.app.video

import java.util.Locale

/**
 * Built-in, zero-network HTML_CANVAS showcase template.
 * Warm obsidian + warm terracotta + ivory editorial palette, deterministic __renderAt(tSec, progress, w, h).
 */
object HtmlSceneTemplates {

    fun buildKineticEditorialDemoHtml(): String = DEMO_HTML

    private val DEMO_HTML: String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>Abel Kinetic Editorial Canvas</title>
<style>
html,body{margin:0;padding:0;overflow:hidden;width:100%;height:100%;background:#0E0D0C;}
#stage{position:fixed;left:0;top:0;width:100%;height:100%;display:block;background:#0E0D0C;}
#veil{position:fixed;left:0;top:0;width:100%;height:100%;pointer-events:none;}
</style>
</head>
<body>
<canvas id="stage"></canvas>
<svg id="veil" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 720 1280" preserveAspectRatio="none" aria-hidden="true">
  <defs>
    <radialGradient id="warmGlow" cx="78%" cy="16%" r="72%">
      <stop offset="0%" stop-color="#E48462" stop-opacity="0.22"/>
      <stop offset="55%" stop-color="#E48462" stop-opacity="0.05"/>
      <stop offset="100%" stop-color="#0E0D0C" stop-opacity="0"/>
    </radialGradient>
    <linearGradient id="ringGrad" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#F8F4EE" stop-opacity="0.55"/>
      <stop offset="50%" stop-color="#E48462" stop-opacity="0.75"/>
      <stop offset="100%" stop-color="#F8F4EE" stop-opacity="0.08"/>
    </linearGradient>
  </defs>
  <rect x="0" y="0" width="720" height="1280" fill="url(#warmGlow)"/>
  <g id="orbitGroup" opacity="0.9">
    <circle id="ringOuter" cx="360" cy="560" r="286" fill="none" stroke="url(#ringGrad)" stroke-width="1.4" stroke-dasharray="760 1040" stroke-linecap="round"/>
    <circle id="ringInner" cx="360" cy="560" r="212" fill="none" stroke="#F8F4EE" stroke-opacity="0.16" stroke-width="1" stroke-dasharray="3 13"/>
    <ellipse id="ringTilt" cx="360" cy="560" rx="318" ry="124" fill="none" stroke="#E48462" stroke-opacity="0.32" stroke-width="1.2" transform="rotate(-24 360 560)"/>
    <circle id="nodeA" cx="360" cy="274" r="5" fill="#E48462"/>
    <circle id="nodeB" cx="576" cy="688" r="4" fill="#F8F4EE"/>
  </g>
  <g id="cornerTicks" fill="none" stroke="#F8F4EE" stroke-opacity="0.35" stroke-width="1.2">
    <path d="M48 92 L48 64 L76 64"/>
    <path d="M644 92 L644 64 L616 64"/>
    <path d="M48 1160 L48 1188 L76 1188"/>
    <path d="M644 1160 L644 1188 L616 1188"/>
  </g>
  <rect x="26" y="26" width="668" height="1228" fill="none" stroke="#F8F4EE" stroke-opacity="0.12" stroke-width="1"/>
</svg>
<script>
(function () {
  'use strict';
  var canvas = document.getElementById('stage');
  var ctx = canvas.getContext('2d');
  var reduce = function (t) {
    return t - Math.floor(t);
  };
  var clamp01 = function (v) {
    return v < 0 ? 0 : (v > 1 ? 1 : v);
  };
  var easeOutExpo = function (v) {
    v = clamp01(v);
    return v >= 1 ? 1 : 1 - Math.pow(2, -10 * v);
  };
  var easeOutCubic = function (v) {
    v = clamp01(v);
    return 1 - Math.pow(1 - v, 3);
  };
  var cubicPoint = function (p0, p1, p2, p3, t) {
    var u = 1 - t;
    var a = u * u * u;
    var b = 3 * u * u * t;
    var c = 3 * u * t * t;
    var d = t * t * t;
    return {
      x: a * p0.x + b * p1.x + c * p2.x + d * p3.x,
      y: a * p0.y + b * p1.y + c * p2.y + d * p3.y
    };
  };
  var seeded = function (i) {
    var x = Math.sin(i * 127.1 + 311.7) * 43758.5453123;
    return x - Math.floor(x);
  };
  var orbit = [
    { p0: {x:-0.10,y:0.18}, p1: {x:0.28,y:0.02}, p2: {x:0.72,y:0.26}, p3: {x:1.10,y:0.14}, color: '228,132,98', width: 5.5 },
    { p0: {x:-0.12,y:0.66}, p1: {x:0.24,y:0.86}, p2: {x:0.70,y:0.38}, p3: {x:1.12,y:0.62}, color: '248,244,238', width: 2.4 },
    { p0: {x:-0.08,y:0.44}, p1: {x:0.34,y:0.30}, p2: {x:0.64,y:0.72}, p3: {x:1.08,y:0.48}, color: '228,132,98', width: 1.6 }
  ];
  var drawOrbit = function (curve, idx, time, prog, w, h) {
    var pts = [];
    var steps = 44;
    var reveal = clamp01(0.22 + prog * 1.05 - idx * 0.06);
    var visible = Math.max(2, Math.floor(steps * reveal));
    for (var i = 0; i <= visible; i++) {
      var t = i / steps;
      var p = cubicPoint(curve.p0, curve.p1, curve.p2, curve.p3, t);
      pts.push({ x: p.x * w, y: p.y * h });
    }
    ctx.save();
    ctx.lineCap = 'round';
    ctx.lineJoin = 'round';
    ctx.strokeStyle = 'rgba(' + curve.color + ',' + (idx === 2 ? 0.28 : 0.52) + ')';
    ctx.lineWidth = Math.max(1, curve.width * (w / 720));
    ctx.shadowColor = 'rgba(' + curve.color + ',0.35)';
    ctx.shadowBlur = 14 * (w / 720);
    ctx.beginPath();
    for (var k = 0; k < pts.length; k++) {
      if (k === 0) ctx.moveTo(pts[k].x, pts[k].y);
      else ctx.lineTo(pts[k].x, pts[k].y);
    }
    ctx.stroke();
    ctx.shadowBlur = 0;
    var particles = 7;
    for (var j = 0; j < particles; j++) {
      var seed = seeded(j + idx * 13);
      var pt = reduce(0.08 + prog * 0.86 + seed * 0.4 + time * 0.035 * (0.6 + seed));
      if (pt > reveal) continue;
      var pos = cubicPoint(curve.p0, curve.p1, curve.p2, curve.p3, pt);
      var px = pos.x * w;
      var py = pos.y * h;
      var pulse = 0.55 + 0.45 * Math.sin(time * 6.0 + j * 1.7 + idx);
      var radius = (2.2 + seed * 4.4) * (w / 720) * (0.75 + pulse * 0.5);
      var halo = ctx.createRadialGradient(px, py, 0, px, py, radius * 4.6);
      halo.addColorStop(0, 'rgba(' + curve.color + ',' + (0.46 * pulse + 0.18) + ')');
      halo.addColorStop(1, 'rgba(' + curve.color + ',0)');
      ctx.fillStyle = halo;
      ctx.beginPath();
      ctx.arc(px, py, radius * 4.6, 0, Math.PI * 2);
      ctx.fill();
      ctx.fillStyle = idx === 1 ? 'rgba(248,244,238,0.9)' : 'rgba(228,132,98,0.95)';
      ctx.beginPath();
      ctx.arc(px, py, radius, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();
  };
  var drawNode = function (x, y, r, time, phase, w) {
    var pulse = 0.5 + 0.5 * Math.sin(time * 5.2 + phase);
    var halo = ctx.createRadialGradient(x, y, 0, x, y, r * 5.5);
    halo.addColorStop(0, 'rgba(228,132,98,' + (0.34 + pulse * 0.24) + ')');
    halo.addColorStop(0.45, 'rgba(228,132,98,' + (0.12 + pulse * 0.08) + ')');
    halo.addColorStop(1, 'rgba(228,132,98,0)');
    ctx.fillStyle = halo;
    ctx.beginPath();
    ctx.arc(x, y, r * 5.5, 0, Math.PI * 2);
    ctx.fill();
    ctx.strokeStyle = 'rgba(248,244,238,' + (0.42 + pulse * 0.3) + ')';
    ctx.lineWidth = Math.max(1, 1.4 * (w / 720));
    ctx.beginPath();
    ctx.arc(x, y, r * (1.2 + pulse * 0.55), 0, Math.PI * 2);
    ctx.stroke();
    ctx.fillStyle = '#E48462';
    ctx.beginPath();
    ctx.arc(x, y, r * 0.55, 0, Math.PI * 2);
    ctx.fill();
  };
  var drawType = function (time, prog, w, h) {
    var s = w / 720;
    var enter = easeOutExpo(prog / 0.24);
    var drift = (1 - enter) * 34 * s;
    ctx.save();
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.save();
    ctx.translate(w * 0.5, h * 0.5);
    ctx.rotate(-0.055);
    ctx.font = '800 ' + Math.round(410 * s) + 'px Georgia, "Times New Roman", serif';
    ctx.fillStyle = 'rgba(248,244,238,0.035)';
    ctx.fillText('V4', 0, 0);
    ctx.restore();
    ctx.font = '600 ' + Math.round(17 * s) + 'px "SFMono-Regular", Consolas, "Liberation Mono", monospace';
    ctx.fillStyle = 'rgba(228,132,98,0.92)';
    ctx.fillText('OFFSCREEN WEBVIEW ENGINE', w * 0.5, h * 0.253 + drift);
    ctx.font = '500 ' + Math.round(22 * s) + 'px "PingFang SC", "Noto Sans CJK SC", sans-serif';
    ctx.fillStyle = 'rgba(248,244,238,0.62)';
    ctx.fillText('端侧网页画布 · 逐帧确定渲染', w * 0.5, h * 0.292 + drift);
    var scale = 1 + 0.035 * Math.sin(time * 2.4) * (0.5 + prog * 0.5);
    ctx.save();
    ctx.translate(w * 0.5, h * 0.452 + drift);
    ctx.scale(scale, scale);
    ctx.font = '800 ' + Math.round(168 * s) + 'px "Noto Serif CJK SC", "Songti SC", Georgia, serif';
    ctx.fillStyle = 'rgba(228,132,98,0.34)';
    ctx.fillText('自由动效', 5 * s, 6 * s);
    ctx.fillStyle = '#F8F4EE';
    ctx.fillText('自由动效', 0, 0);
    ctx.restore();
    var lineW = (w * 0.5) * easeOutCubic(prog / 0.36);
    ctx.strokeStyle = 'rgba(228,132,98,0.86)';
    ctx.lineWidth = Math.max(2, 3 * s);
    ctx.beginPath();
    ctx.moveTo(w * 0.5 - lineW, h * 0.565);
    ctx.lineTo(w * 0.5 + lineW, h * 0.565);
    ctx.stroke();
    ctx.font = '600 ' + Math.round(26 * s) + 'px "SFMono-Regular", Consolas, monospace';
    ctx.fillStyle = 'rgba(248,244,238,0.86)';
    var metric = String(Math.round(100 * easeOutCubic(prog / 0.9))).padStart(2, '0');
    ctx.fillText('VECTOR ' + metric + '% KINETIC', w * 0.5, h * 0.638 + (1 - enter) * 18 * s);
    ctx.font = '500 ' + Math.round(19 * s) + 'px "PingFang SC", "Noto Sans CJK SC", sans-serif';
    ctx.fillStyle = 'rgba(248,244,238,0.46)';
    ctx.fillText('贝塞尔粒子轨道 · 节点脉冲 · 热陶土景深光晕', w * 0.5, h * 0.688 + (1 - enter) * 12 * s);
    var chips = [['24', 'FPS'], ['0', 'NETWORK'], ['64', 'KB CAP']];
    var chipY = h * 0.775;
    for (var c = 0; c < chips.length; c++) {
      var cxp = w * (0.25 + c * 0.25);
      var ca = easeOutCubic((prog - 0.12 - c * 0.05) / 0.26);
      if (ca <= 0) continue;
      ctx.globalAlpha = ca;
      ctx.font = '700 ' + Math.round(30 * s) + 'px Georgia, serif';
      ctx.fillStyle = '#F8F4EE';
      ctx.fillText(chips[c][0], cxp, chipY);
      ctx.font = '500 ' + Math.round(12 * s) + 'px "SFMono-Regular", Consolas, monospace';
      ctx.fillStyle = 'rgba(228,132,98,0.9)';
      ctx.fillText(chips[c][1], cxp, chipY + 26 * s);
      ctx.globalAlpha = 1;
    }
    ctx.restore();
  };
  window.__renderAt = function (tSec, progress, w, h) {
    w = Math.max(1, Math.round(w || 720));
    h = Math.max(1, Math.round(h || 1280));
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
    var time = Number(tSec) || 0;
    var prog = clamp01(Number(progress) || 0);
    ctx.clearRect(0, 0, w, h);
    var bg = ctx.createLinearGradient(0, 0, w, h);
    bg.addColorStop(0, '#0E0D0C');
    bg.addColorStop(0.52, '#151210');
    bg.addColorStop(1, '#0E0D0C');
    ctx.fillStyle = bg;
    ctx.fillRect(0, 0, w, h);
    var glowX = w * (0.76 + 0.04 * Math.sin(time * 0.8));
    var glowY = h * (0.18 + 0.02 * Math.cos(time * 0.6));
    var glowR = Math.max(w, h) * (0.62 + 0.05 * Math.sin(time * 1.1));
    var glow = ctx.createRadialGradient(glowX, glowY, 0, glowX, glowY, glowR);
    glow.addColorStop(0, 'rgba(228,132,98,0.22)');
    glow.addColorStop(0.42, 'rgba(228,132,98,0.075)');
    glow.addColorStop(1, 'rgba(228,132,98,0)');
    ctx.fillStyle = glow;
    ctx.fillRect(0, 0, w, h);
    ctx.strokeStyle = 'rgba(248,244,238,0.08)';
    ctx.lineWidth = Math.max(1, w / 720);
    for (var r = 0; r < 6; r++) {
      var ry = h * (0.12 + r * 0.152);
      ctx.beginPath();
      ctx.moveTo(w * 0.08, ry);
      ctx.lineTo(w * 0.92, ry);
      ctx.stroke();
    }
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    for (var i = 0; i < orbit.length; i++) drawOrbit(orbit[i], i, time, prog, w, h);
    ctx.restore();
    var nodePulse = 0.5 + 0.5 * Math.sin(time * 4.6);
    drawNode(w * 0.5, h * 0.215 + nodePulse * 4 * (w / 720), 8 * (w / 720), time, 0.2, w);
    drawNode(w * 0.802, h * 0.538 + nodePulse * 5 * (w / 720), 6 * (w / 720), time, 1.7, w);
    drawNode(w * 0.198, h * 0.438 - nodePulse * 4 * (w / 720), 5 * (w / 720), time, 3.1, w);
    drawType(time, prog, w, h);
    var vig = ctx.createRadialGradient(w * 0.5, h * 0.48, Math.min(w, h) * 0.28, w * 0.5, h * 0.48, Math.max(w, h) * 0.72);
    vig.addColorStop(0, 'rgba(14,13,12,0)');
    vig.addColorStop(0.72, 'rgba(14,13,12,0.16)');
    vig.addColorStop(1, 'rgba(14,13,12,0.62)');
    ctx.fillStyle = vig;
    ctx.fillRect(0, 0, w, h);
    var ringOuter = document.getElementById('ringOuter');
    if (ringOuter) {
      ringOuter.setAttribute('stroke-dashoffset', String(80 - prog * 190));
      ringOuter.setAttribute('opacity', String(0.55 + 0.3 * Math.sin(time * 2.2 + 0.4)));
    }
    var ringTilt = document.getElementById('ringTilt');
    if (ringTilt) {
      ringTilt.setAttribute('opacity', String(0.5 + 0.32 * Math.cos(time * 3.1)));
      ringTilt.setAttribute('transform', 'rotate(' + (-24 + Math.sin(time * 1.6) * 4) + ' 360 560)');
    }
    var nodeA = document.getElementById('nodeA');
    if (nodeA) {
      nodeA.setAttribute('r', String(4.6 + 2.2 * Math.sin(time * 5.0)));
      nodeA.setAttribute('opacity', String(0.68 + 0.28 * Math.cos(time * 5.0)));
    }
    var nodeB = document.getElementById('nodeB');
    if (nodeB) {
      nodeB.setAttribute('r', String(3.8 + 1.8 * Math.sin(time * 4.1 + 1.3)));
    }
    return 'OK';
  };
})();
</script>
</body>
</html>
""".trimIndent()

    /** All built-in template ids accepted by `templateById`. */
    val ALL_TEMPLATE_IDS: List<String> = listOf(
        "kinetic_editorial_demo",
        "cinema_title_card",
        "glass_3d_metrics",
        "film_gallery_reel",
        "audio_pulse_spectrum",
    )

    fun templateById(id: String): String? = when (id.trim().lowercase(Locale.ROOT)) {
        "kinetic_editorial_demo", "kinetic_editorial", "demo", "editorial" -> buildKineticEditorialDemoHtml()
        "cinema_title_card", "cinema", "title_card", "cinema_title" -> buildCinemaTitleCardHtml()
        "glass_3d_metrics", "glass_metrics", "3d_metrics", "glass" -> buildGlass3dMetricsHtml()
        "film_gallery_reel", "film_gallery", "gallery", "reel" -> buildFilmGalleryReelHtml()
        "audio_pulse_spectrum", "audio_pulse", "spectrum", "audio" -> buildAudioPulseSpectrumHtml()
        else -> null
    }

    fun buildCinemaTitleCardHtml(): String = CINEMA_TITLE_CARD_HTML

    fun buildGlass3dMetricsHtml(): String = GLASS_3D_METRICS_HTML

    fun buildFilmGalleryReelHtml(): String = FILM_GALLERY_REEL_HTML

    fun buildAudioPulseSpectrumHtml(): String = AUDIO_PULSE_SPECTRUM_HTML

    /** Movie title card: Tyndall god rays, anamorphic silk streak, 2.39:1 warm-obsidian matte bars. */
    private val CINEMA_TITLE_CARD_HTML: String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>Abel Cinema Title Card</title>
<style>
html,body{margin:0;padding:0;overflow:hidden;width:100%;height:100%;background:#0E0D0C;}
#stage{position:fixed;left:0;top:0;width:100%;height:100%;display:block;background:#0E0D0C;}
</style>
</head>
<body>
<canvas id="stage"></canvas>
<script>
(function () {
  'use strict';
  var canvas = document.getElementById('stage');
  var ctx = canvas.getContext('2d');
  var clamp01 = function (v) { v = Number(v); if (!(v > 0)) return 0; return v > 1 ? 1 : v; };
  var easeOut = function (v) { v = clamp01(v); return 1 - Math.pow(1 - v, 3); };
  var seed = function (i) { var x = Math.sin(i * 127.1 + 311.7) * 43758.5453; return x - Math.floor(x); };
  var drawBeams = function (w, h, time, prog, rms) {
    var ox = w * 0.72;
    var oy = -h * 0.06;
    var beams = 7;
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    for (var i = 0; i < beams; i++) {
      var center = -0.62 + i * 0.20 + Math.sin(time * 0.6 + i * 0.8) * 0.025;
      var len = h * 1.5;
      var ex = ox + Math.sin(center) * len;
      var ey = oy + Math.cos(center) * len;
      var px = Math.cos(center) * h * 0.10;
      var py = -Math.sin(center) * h * 0.10;
      var a = (0.10 + 0.05 * seed(i + 11)) * (0.72 + 0.40 * rms) * (0.55 + 0.45 * easeOut(prog / 0.4));
      var grad = ctx.createLinearGradient(ox, oy, ex, ey);
      grad.addColorStop(0, 'rgba(248,230,206,' + a.toFixed(3) + ')');
      grad.addColorStop(0.5, 'rgba(231,179,122,' + (a * 0.55).toFixed(3) + ')');
      grad.addColorStop(1, 'rgba(228,132,98,0)');
      ctx.fillStyle = grad;
      ctx.beginPath();
      ctx.moveTo(ox, oy);
      ctx.lineTo(ex - px, ey - py);
      ctx.lineTo(ex + px, ey + py);
      ctx.closePath();
      ctx.fill();
    }
    for (var d = 0; d < 26; d++) {
      var ang = -0.62 + seed(d * 3 + 1) * 1.25;
      var dist = (seed(d * 3 + 2) * 0.82 + prog * (0.4 + 0.3 * seed(d + 9))) * h * 1.1;
      var dx = ox + Math.sin(ang) * dist;
      var dy = oy + Math.cos(ang) * dist;
      if (dy < 0 || dy > h) continue;
      if (Math.abs(Math.sin(ang * 5.4 + time * 0.2)) > 0.82) continue;
      var tw = 0.5 + 0.5 * Math.sin(time * 5.5 + d * 1.7);
      var r = (1.2 + 2.6 * seed(d * 7 + 5)) * (w / 720);
      ctx.fillStyle = 'rgba(248,244,238,' + (0.30 + 0.35 * tw).toFixed(3) + ')';
      ctx.beginPath();
      ctx.arc(dx, dy, r, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();
  };
  window.__renderAt = function (tSec, progress, w, h, audioRms) {
    w = Math.max(1, Math.round(w || 720));
    h = Math.max(1, Math.round(h || 1280));
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
    var time = Number(tSec) || 0;
    var prog = clamp01(progress);
    var rms = clamp01(audioRms);
    var s = w / 720;
    ctx.clearRect(0, 0, w, h);
    var bg = ctx.createLinearGradient(0, 0, w * 0.4, h);
    bg.addColorStop(0, '#0E0D0C');
    bg.addColorStop(0.46, '#1B1511');
    bg.addColorStop(1, '#0E0D0C');
    ctx.fillStyle = bg;
    ctx.fillRect(0, 0, w, h);
    var pool = ctx.createRadialGradient(w * 0.72, h * 0.28, 0, w * 0.72, h * 0.28, Math.max(w, h) * 0.72);
    pool.addColorStop(0, 'rgba(231,179,122,' + (0.26 + 0.08 * rms).toFixed(3) + ')');
    pool.addColorStop(0.5, 'rgba(228,132,98,0.10)');
    pool.addColorStop(1, 'rgba(14,13,12,0)');
    ctx.fillStyle = pool;
    ctx.fillRect(0, 0, w, h);
    drawBeams(w, h, time, prog, rms);
    var cy = h * 0.44;
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    var bandH = 22 * s * (1 + 0.3 * rms);
    var silk = ctx.createLinearGradient(0, cy - bandH, 0, cy + bandH);
    silk.addColorStop(0, 'rgba(231,179,122,0)');
    silk.addColorStop(0.5, 'rgba(247,210,178,0.72)');
    silk.addColorStop(1, 'rgba(231,179,122,0)');
    ctx.fillStyle = silk;
    ctx.fillRect(0, cy - bandH, w, bandH * 2);
    var core = ctx.createLinearGradient(w * 0.12, 0, w * 0.88, 0);
    core.addColorStop(0, 'rgba(248,244,238,0)');
    core.addColorStop(0.5, 'rgba(248,244,238,0.80)');
    core.addColorStop(1, 'rgba(248,244,238,0)');
    ctx.fillStyle = core;
    ctx.fillRect(w * 0.12, cy - 2.4 * s, w * 0.76, 4.8 * s);
    ctx.restore();
    var enter = easeOut(prog / 0.32);
    var drift = (1 - enter) * 26 * s;
    ctx.save();
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.font = '600 ' + Math.round(15 * s) + 'px "SFMono-Regular", Consolas, "Liberation Mono", monospace';
    ctx.fillStyle = 'rgba(228,132,98,' + (0.85 * enter).toFixed(3) + ')';
    ctx.fillText('ABEL CINEMATIC PRESENTS', w * 0.5, h * 0.335 + drift);
    var titleSize = Math.round(104 * s);
    ctx.font = '800 ' + titleSize + 'px "Noto Serif CJK SC", "Songti SC", Georgia, serif';
    ctx.fillStyle = 'rgba(228,132,98,0.34)';
    ctx.fillText('光影入画', w * 0.5 + 4 * s, cy + 8 * s + drift);
    ctx.fillStyle = '#F8F4EE';
    ctx.globalAlpha = 0.25 + 0.75 * enter;
    ctx.fillText('光影入画', w * 0.5, cy - 30 * s + drift);
    ctx.globalAlpha = 1;
    var sweep = ((time * 0.24 + prog * 0.9) % 1.4) - 0.2;
    var sx = w * (0.5 + sweep * 0.62);
    ctx.save();
    ctx.beginPath();
    ctx.rect(sx - 46 * s, cy - titleSize, 92 * s, titleSize * 1.6);
    ctx.clip();
    var hi = ctx.createLinearGradient(sx - 46 * s, 0, sx + 46 * s, 0);
    hi.addColorStop(0, 'rgba(228,132,98,0)');
    hi.addColorStop(0.5, 'rgba(255,236,214,0.92)');
    hi.addColorStop(1, 'rgba(228,132,98,0)');
    ctx.fillStyle = hi;
    ctx.fillText('光影入画', w * 0.5, cy - 30 * s + drift);
    ctx.restore();
    var subIn = easeOut((prog - 0.18) / 0.34);
    ctx.font = '600 ' + Math.round(20 * s) + 'px "SFMono-Regular", Consolas, "Liberation Mono", monospace';
    ctx.fillStyle = 'rgba(248,244,238,' + (0.78 * subIn).toFixed(3) + ')';
    ctx.fillText('A  CINEMATIC  TITLE  CARD', w * 0.5, h * 0.545 + (1 - subIn) * 14 * s);
    var sub2In = easeOut((prog - 0.32) / 0.34);
    ctx.font = '500 ' + Math.round(17 * s) + 'px "PingFang SC", "Noto Sans CJK SC", sans-serif';
    ctx.fillStyle = 'rgba(248,244,238,' + (0.48 * sub2In).toFixed(3) + ')';
    ctx.fillText('丁达尔体积光 · 宽银幕丝绸光条 · 2.39:1 电影遮幅', w * 0.5, h * 0.585 + (1 - sub2In) * 10 * s);
    var lineW = w * 0.30 * easeOut(prog / 0.5);
    ctx.strokeStyle = 'rgba(228,132,98,0.82)';
    ctx.lineWidth = Math.max(1.5, 2.4 * s);
    ctx.beginPath();
    ctx.moveTo(w * 0.5 - lineW, h * 0.625);
    ctx.lineTo(w * 0.5 + lineW, h * 0.625);
    ctx.stroke();
    ctx.restore();
    var barH = h * 0.085 * (0.82 + 0.18 * easeOut(prog / 0.2));
    ctx.fillStyle = 'rgba(14,13,12,0.97)';
    ctx.fillRect(0, 0, w, barH);
    ctx.fillRect(0, h - barH, w, h);
    ctx.fillStyle = 'rgba(248,244,238,0.16)';
    ctx.fillRect(0, barH, w, 1.4 * s);
    ctx.fillRect(0, h - barH - 1.4 * s, w, 1.4 * s);
    var vig = ctx.createRadialGradient(w * 0.5, h * 0.46, Math.min(w, h) * 0.28, w * 0.5, h * 0.46, Math.max(w, h) * 0.72);
    vig.addColorStop(0, 'rgba(14,13,12,0)');
    vig.addColorStop(0.72, 'rgba(14,13,12,0.18)');
    vig.addColorStop(1, 'rgba(14,13,12,0.66)');
    ctx.fillStyle = vig;
    ctx.fillRect(0, 0, w, h);
    return 'OK';
  };
})();
</script>
</body>
</html>
""".trimIndent()

    /** Pseudo-3D frosted glass metric dashboard with perspective cards, counters and sparklines. */
    private val GLASS_3D_METRICS_HTML: String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>Abel Glass 3D Metrics</title>
<style>
html,body{margin:0;padding:0;overflow:hidden;width:100%;height:100%;background:#12100E;}
#stage{position:fixed;left:0;top:0;width:100%;height:100%;display:block;background:#12100E;}
</style>
</head>
<body>
<canvas id="stage"></canvas>
<script>
(function () {
  'use strict';
  var canvas = document.getElementById('stage');
  var ctx = canvas.getContext('2d');
  var clamp01 = function (v) { v = Number(v); if (!(v > 0)) return 0; return v > 1 ? 1 : v; };
  var easeOut = function (v) { v = clamp01(v); return 1 - Math.pow(1 - v, 3); };
  var easeInOut = function (v) { v = clamp01(v); return v < 0.5 ? 4 * v * v * v : 1 - Math.pow(-2 * v + 2, 3) / 2; };
  var seed = function (i) { var x = Math.sin(i * 127.1 + 311.7) * 43758.5453; return x - Math.floor(x); };
  var cards = [
    { label: '留存率', unit: '%', from: 0, to: 98, y: 0.365, skew: 0.05, hue: '228,132,98' },
    { label: '转化倍率', unit: 'x', from: 0, to: 2.4, y: 0.535, skew: -0.04, hue: '231,179,122' },
    { label: '端侧延迟', unit: 'ms', from: 120, to: 64, y: 0.705, skew: 0.03, hue: '248,224,196' }
  ];
  var drawCard = function (card, idx, w, h, prog, time, rms, s) {
    var cardIn = easeOut((prog - 0.08 - idx * 0.10) / 0.42);
    if (cardIn <= 0.001) return;
    var cx = w * 0.5;
    var cy = h * card.y + (1 - cardIn) * 46 * s;
    var cw = w * 0.78;
    var ch = h * 0.135;
    ctx.save();
    ctx.translate(cx, cy);
    ctx.transform(1, card.skew * 0.18, -0.16 + card.skew, 0.92, 0, 0);
    ctx.scale(cardIn, cardIn);
    ctx.globalAlpha = cardIn;
    var r = 26 * s;
    ctx.beginPath();
    ctx.moveTo(-cw / 2 + r, -ch / 2);
    ctx.lineTo(cw / 2 - r, -ch / 2);
    ctx.quadraticCurveTo(cw / 2, -ch / 2, cw / 2, -ch / 2 + r);
    ctx.lineTo(cw / 2, ch / 2 - r);
    ctx.quadraticCurveTo(cw / 2, ch / 2, cw / 2 - r, ch / 2);
    ctx.lineTo(-cw / 2 + r, ch / 2);
    ctx.quadraticCurveTo(-cw / 2, ch / 2, -cw / 2, ch / 2 - r);
    ctx.lineTo(-cw / 2, -ch / 2 + r);
    ctx.quadraticCurveTo(-cw / 2, -ch / 2, -cw / 2 + r, -ch / 2);
    ctx.closePath();
    var glass = ctx.createLinearGradient(-cw / 2, -ch / 2, cw / 2, ch / 2);
    glass.addColorStop(0, 'rgba(248,244,238,0.16)');
    glass.addColorStop(0.45, 'rgba(231,179,122,0.08)');
    glass.addColorStop(1, 'rgba(228,132,98,0.05)');
    ctx.fillStyle = glass;
    ctx.fill();
    ctx.lineWidth = Math.max(1.2, 1.8 * s);
    var edge = ctx.createLinearGradient(-cw / 2, -ch / 2, cw / 2, ch / 2);
    edge.addColorStop(0, 'rgba(248,244,238,0.72)');
    edge.addColorStop(0.5, 'rgba(228,132,98,0.36)');
    edge.addColorStop(1, 'rgba(248,244,238,0.10)');
    ctx.strokeStyle = edge;
    ctx.stroke();
    ctx.beginPath();
    ctx.rect(-cw / 2 + 2 * s, -ch / 2 + 2 * s, cw - 4 * s, ch * 0.46);
    ctx.clip();
    var sheen = ctx.createLinearGradient(-cw / 2, -ch / 2, cw * 0.1, ch * 0.1);
    sheen.addColorStop(0, 'rgba(248,244,238,0.26)');
    sheen.addColorStop(1, 'rgba(248,244,238,0)');
    ctx.fillStyle = sheen;
    ctx.fillRect(-cw / 2, -ch / 2, cw, ch * 0.5);
    ctx.restore();
    ctx.save();
    ctx.translate(cx, cy + (1 - cardIn) * 46 * s);
    ctx.transform(1, card.skew * 0.18, -0.16 + card.skew, 0.92, 0, 0);
    ctx.globalAlpha = cardIn;
    var valueEase = easeInOut((prog - 0.12 - idx * 0.10) / 0.62);
    var value = card.from + (card.to - card.from) * valueEase;
    var valueText = card.unit === 'x' ? value.toFixed(1) : String(Math.round(value));
    ctx.textBaseline = 'middle';
    ctx.textAlign = 'left';
    ctx.font = '600 ' + Math.round(20 * s) + 'px "PingFang SC", "Noto Sans CJK SC", sans-serif';
    ctx.fillStyle = 'rgba(248,244,238,0.72)';
    ctx.fillText(card.label, -cw / 2 + 34 * s, -ch * 0.16);
    ctx.font = '700 ' + Math.round(58 * s) + 'px Georgia, "Times New Roman", serif';
    ctx.fillStyle = '#F8F4EE';
    ctx.fillText(valueText, -cw / 2 + 34 * s, ch * 0.16);
    var vtW = ctx.measureText(valueText).width;
    ctx.font = '600 ' + Math.round(22 * s) + 'px "SFMono-Regular", Consolas, monospace';
    ctx.fillStyle = 'rgba(228,132,98,0.92)';
    ctx.fillText(card.unit, -cw / 2 + 44 * s + vtW, ch * 0.20);
    var barLeft = cw * 0.08;
    var barW = cw * 0.34;
    var barY = ch * 0.14;
    ctx.fillStyle = 'rgba(248,244,238,0.12)';
    ctx.fillRect(barLeft, barY, barW, 8 * s);
    var fillGrad = ctx.createLinearGradient(barLeft, 0, barLeft + barW, 0);
    fillGrad.addColorStop(0, 'rgba(' + card.hue + ',0.95)');
    fillGrad.addColorStop(1, 'rgba(248,244,238,0.85)');
    ctx.fillStyle = fillGrad;
    ctx.fillRect(barLeft, barY, barW * Math.max(0.06, valueEase), 8 * s);
    ctx.strokeStyle = 'rgba(' + card.hue + ',0.85)';
    ctx.lineWidth = Math.max(1.4, 2.4 * s);
    ctx.beginPath();
    var pts = 18;
    for (var p = 0; p <= pts; p++) {
      if (p > Math.floor(pts * valueEase)) break;
      var px = barLeft + barW * (p / pts);
      var py = -ch * 0.20 - (Math.sin(p * 0.9 + idx * 1.7 + time * 1.4) * 0.5 + 0.5) * ch * 0.16 - rms * 6 * s;
      if (p === 0) ctx.moveTo(px, py); else ctx.lineTo(px, py);
    }
    ctx.stroke();
    ctx.restore();
  };
  window.__renderAt = function (tSec, progress, w, h, audioRms) {
    w = Math.max(1, Math.round(w || 720));
    h = Math.max(1, Math.round(h || 1280));
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
    var time = Number(tSec) || 0;
    var prog = clamp01(progress);
    var rms = clamp01(audioRms);
    var s = w / 720;
    ctx.setTransform(1, 0, 0, 1, 0, 0);
    ctx.clearRect(0, 0, w, h);
    var bg = ctx.createLinearGradient(0, 0, w, h);
    bg.addColorStop(0, '#12100E');
    bg.addColorStop(0.5, '#1B1612');
    bg.addColorStop(1, '#100E0D');
    ctx.fillStyle = bg;
    ctx.fillRect(0, 0, w, h);
    var glow = ctx.createRadialGradient(w * 0.76, h * 0.18, 0, w * 0.76, h * 0.18, Math.max(w, h) * 0.7);
    glow.addColorStop(0, 'rgba(228,132,98,' + (0.24 + 0.06 * rms).toFixed(3) + ')');
    glow.addColorStop(0.5, 'rgba(228,132,98,0.07)');
    glow.addColorStop(1, 'rgba(18,16,14,0)');
    ctx.fillStyle = glow;
    ctx.fillRect(0, 0, w, h);
    ctx.strokeStyle = 'rgba(248,244,238,0.05)';
    ctx.lineWidth = Math.max(1, w / 720);
    for (var g = 0; g < 8; g++) {
      var gy = h * (0.16 + g * 0.095);
      ctx.beginPath();
      ctx.moveTo(w * 0.06, gy);
      ctx.lineTo(w * 0.94, gy + Math.sin(time * 0.4 + g) * 2 * s);
      ctx.stroke();
    }
    ctx.save();
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    var headIn = easeOut(prog / 0.30);
    ctx.font = '600 ' + Math.round(15 * s) + 'px "SFMono-Regular", Consolas, "Liberation Mono", monospace';
    ctx.fillStyle = 'rgba(228,132,98,' + (0.9 * headIn).toFixed(3) + ')';
    ctx.fillText('GLASS 3D METRICS', w * 0.5, h * 0.175 + (1 - headIn) * 12 * s);
    ctx.font = '800 ' + Math.round(46 * s) + 'px "Noto Serif CJK SC", "Songti SC", Georgia, serif';
    ctx.fillStyle = 'rgba(248,244,238,' + headIn.toFixed(3) + ')';
    ctx.fillText('毛玻璃三维仪表盘', w * 0.5, h * 0.225 + (1 - headIn) * 12 * s);
    ctx.restore();
    for (var i = 0; i < cards.length; i++) {
      drawCard(cards[i], i, w, h, prog, time, rms, s);
    }
    var bottomIn = easeOut((prog - 0.4) / 0.4);
    ctx.save();
    ctx.textAlign = 'center';
    ctx.font = '500 ' + Math.round(16 * s) + 'px "PingFang SC", "Noto Sans CJK SC", sans-serif';
    ctx.fillStyle = 'rgba(248,244,238,' + (0.44 * bottomIn).toFixed(3) + ')';
    ctx.fillText('透视毛玻璃 · 实时数值动画 · 暖金微光', w * 0.5, h * 0.83);
    ctx.restore();
    var vig = ctx.createRadialGradient(w * 0.5, h * 0.48, Math.min(w, h) * 0.30, w * 0.5, h * 0.48, Math.max(w, h) * 0.74);
    vig.addColorStop(0, 'rgba(14,13,12,0)');
    vig.addColorStop(0.74, 'rgba(14,13,12,0.18)');
    vig.addColorStop(1, 'rgba(14,13,12,0.62)');
    ctx.fillStyle = vig;
    ctx.fillRect(0, 0, w, h);
    return 'OK';
  };
})();
</script>
</body>
</html>
""".trimIndent()

    /** Polaroid / film-strip gallery reading `window.__assets.bg`; falls back to warm paper texture. */
    private val FILM_GALLERY_REEL_HTML: String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>Abel Film Gallery Reel</title>
<style>
html,body{margin:0;padding:0;overflow:hidden;width:100%;height:100%;background:#F4EEE5;}
#stage{position:fixed;left:0;top:0;width:100%;height:100%;display:block;background:#F4EEE5;}
</style>
</head>
<body>
<canvas id="stage"></canvas>
<script>
(function () {
  'use strict';
  var canvas = document.getElementById('stage');
  var ctx = canvas.getContext('2d');
  var clamp01 = function (v) { v = Number(v); if (!(v > 0)) return 0; return v > 1 ? 1 : v; };
  var easeOut = function (v) { v = clamp01(v); return 1 - Math.pow(1 - v, 3); };
  var seed = function (i) { var x = Math.sin(i * 127.1 + 311.7) * 43758.5453; return x - Math.floor(x); };
  var imgState = { src: '', img: null, ok: false };
  var ensureImage = function () {
    var assets = window.__assets || {};
    var src = (typeof assets.bg === 'string') ? assets.bg : '';
    if (src && src.indexOf('data:image/') !== 0) src = '';
    if (!src) {
      imgState.src = '';
      imgState.img = null;
      imgState.ok = false;
      return;
    }
    if (imgState.src !== src) {
      imgState.src = src;
      imgState.ok = false;
      var im = new Image();
      im.onload = function () { imgState.ok = true; };
      im.src = src;
      imgState.img = im;
    }
    if (imgState.img && imgState.img.complete && imgState.img.naturalWidth > 0) {
      imgState.ok = true;
    }
  };
  var drawCover = function (img, dx, dy, dw, dh, ox, oy) {
    var iw = img.naturalWidth || img.width;
    var ih = img.naturalHeight || img.height;
    if (iw <= 0 || ih <= 0) return false;
    var srcRatio = iw / ih;
    var dstRatio = dw / dh;
    var sw, sh, sx, sy;
    if (srcRatio > dstRatio) {
      sh = ih;
      sw = ih * dstRatio;
    } else {
      sw = iw;
      sh = iw / dstRatio;
    }
    sx = (iw - sw) * clamp01(ox);
    sy = (ih - sh) * clamp01(oy);
    ctx.drawImage(img, sx, sy, sw, sh, dx, dy, dw, dh);
    return true;
  };
  var drawPolaroid = function (idx, x, y, pw, ph, rot, prog, time, s) {
    var appear = easeOut((prog - 0.06 - idx * 0.12) / 0.42);
    if (appear <= 0.001) return;
    ctx.save();
    ctx.translate(x, y + (1 - appear) * 60 * s);
    ctx.rotate(rot + Math.sin(time * 0.8 + idx * 1.3) * 0.012);
    ctx.scale(appear, appear);
    ctx.globalAlpha = appear;
    ctx.fillStyle = 'rgba(14,13,12,0.26)';
    ctx.beginPath();
    ctx.rect(-pw / 2 + 6 * s, -ph / 2 + 10 * s, pw, ph);
    ctx.fill();
    ctx.fillStyle = '#F8F4EE';
    ctx.beginPath();
    ctx.rect(-pw / 2, -ph / 2, pw, ph);
    ctx.fill();
    var padX = pw * 0.075;
    var padTop = ph * 0.075;
    var imgW = pw - padX * 2;
    var imgH = ph * 0.66;
    var imgX = -pw / 2 + padX;
    var imgY = -ph / 2 + padTop;
    var drew = false;
    if (imgState.ok && imgState.img) {
      try {
        ctx.save();
        ctx.beginPath();
        ctx.rect(imgX, imgY, imgW, imgH);
        ctx.clip();
        drew = drawCover(imgState.img, imgX, imgY, imgW, imgH, 0.15 + idx * 0.30, 0.25 + idx * 0.18);
        ctx.restore();
      } catch (e) {
        drew = false;
      }
    }
    if (!drew) {
      var paper = ctx.createLinearGradient(imgX, imgY, imgX + imgW, imgY + imgH);
      paper.addColorStop(0, '#E48462');
      paper.addColorStop(0.55, '#E7B37A');
      paper.addColorStop(1, '#F4EEE5');
      ctx.fillStyle = paper;
      ctx.fillRect(imgX, imgY, imgW, imgH);
      ctx.fillStyle = 'rgba(248,244,238,0.86)';
      ctx.beginPath();
      ctx.arc(imgX + imgW * 0.5, imgY + imgH * 0.42, imgW * 0.17, 0, Math.PI * 2);
      ctx.fill();
      ctx.fillStyle = 'rgba(22,19,17,0.75)';
      for (var k = 0; k < 3; k++) {
        ctx.beginPath();
        ctx.arc(imgX + imgW * (0.36 + k * 0.14), imgY + imgH * 0.78, 4.5 * s, 0, Math.PI * 2);
        ctx.fill();
      }
      ctx.fillStyle = 'rgba(248,244,238,0.88)';
      ctx.font = '500 ' + Math.round(15 * s) + 'px "PingFang SC", "Noto Sans CJK SC", sans-serif';
      ctx.textAlign = 'center';
      ctx.fillText('暖纸质感', imgX + imgW * 0.5, imgY + imgH * 0.90);
    }
    ctx.strokeStyle = 'rgba(22,19,17,0.16)';
    ctx.lineWidth = Math.max(1, 1.4 * s);
    ctx.strokeRect(imgX, imgY, imgW, imgH);
    ctx.fillStyle = '#1F1A17';
    ctx.font = '600 ' + Math.round(17 * s) + 'px "SFMono-Regular", Consolas, "Liberation Mono", monospace';
    ctx.textAlign = 'left';
    ctx.fillText('FRAME 0' + (idx + 1), -pw / 2 + padX, ph / 2 - 34 * s);
    ctx.fillStyle = 'rgba(168,85,62,0.9)';
    ctx.beginPath();
    ctx.arc(pw / 2 - padX - 8 * s, ph / 2 - 40 * s, 5 * s, 0, Math.PI * 2);
    ctx.fill();
    ctx.restore();
  };
  window.__renderAt = function (tSec, progress, w, h, audioRms) {
    w = Math.max(1, Math.round(w || 720));
    h = Math.max(1, Math.round(h || 1280));
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
    var time = Number(tSec) || 0;
    var prog = clamp01(progress);
    var rms = clamp01(audioRms);
    var s = w / 720;
    ensureImage();
    ctx.setTransform(1, 0, 0, 1, 0, 0);
    ctx.clearRect(0, 0, w, h);
    var bg = ctx.createLinearGradient(0, 0, w, h);
    bg.addColorStop(0, '#F4EEE5');
    bg.addColorStop(0.5, '#F0E7DA');
    bg.addColorStop(1, '#E9DECF');
    ctx.fillStyle = bg;
    ctx.fillRect(0, 0, w, h);
    var warmth = ctx.createRadialGradient(w * 0.2, h * 0.1, 0, w * 0.2, h * 0.1, Math.max(w, h) * 0.8);
    warmth.addColorStop(0, 'rgba(248,244,238,0.9)');
    warmth.addColorStop(1, 'rgba(244,238,229,0)');
    ctx.fillStyle = warmth;
    ctx.fillRect(0, 0, w, h);
    ctx.strokeStyle = 'rgba(160,120,90,0.10)';
    ctx.lineWidth = Math.max(1, w / 720);
    for (var r = 0; r < 9; r++) {
      var ry = h * (0.08 + r * 0.11);
      ctx.beginPath();
      ctx.moveTo(w * 0.04, ry);
      ctx.lineTo(w * 0.96, ry);
      ctx.stroke();
    }
    ctx.save();
    ctx.translate(w * 0.5, h * 0.46);
    ctx.rotate(-0.07 + Math.sin((prog * 2.0 + time * 0.25) * Math.PI) * 0.012);
    var stripW = w * 1.28;
    var stripH = h * 0.50;
    ctx.fillStyle = '#161311';
    ctx.fillRect(-stripW / 2, -stripH / 2, stripW, stripH);
    ctx.fillStyle = 'rgba(244,238,229,0.82)';
    var holes = 12;
    for (var j = 0; j < holes; j++) {
      var hx = -stripW / 2 + stripW * (j + 0.5) / holes;
      ctx.fillRect(hx - 10 * s, -stripH / 2 + 12 * s, 20 * s, 24 * s);
      ctx.fillRect(hx - 10 * s, stripH / 2 - 36 * s, 20 * s, 24 * s);
    }
    var slideX = Math.sin(time * 0.5 + prog * 2.4) * w * 0.05 * (0.4 + 0.6 * rms);
    ctx.fillStyle = '#241C17';
    ctx.fillRect(-stripW / 2 + stripW * 0.08 + slideX, -stripH / 2 + 50 * s, stripW * 0.34, stripH - 100 * s);
    ctx.fillRect(stripW * 0.07 + slideX, -stripH / 2 + 50 * s, stripW * 0.34, stripH - 100 * s);
    ctx.fillRect(stripW * 0.48 + slideX, -stripH / 2 + 50 * s, stripW * 0.34, stripH - 100 * s);
    ctx.restore();
    var pw = w * 0.36;
    var ph = h * 0.29;
    drawPolaroid(0, w * 0.27, h * 0.40, pw, ph, -0.10, prog, time, s);
    drawPolaroid(1, w * 0.70, h * 0.46, pw, ph, 0.09, prog, time, s);
    drawPolaroid(2, w * 0.44, h * 0.66, pw, ph, -0.03, prog, time, s);
    ctx.save();
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    var headIn = easeOut(prog / 0.28);
    ctx.font = '600 ' + Math.round(14 * s) + 'px "SFMono-Regular", Consolas, "Liberation Mono", monospace';
    ctx.fillStyle = 'rgba(168,85,62,' + (0.9 * headIn).toFixed(3) + ')';
    ctx.fillText('FILM GALLERY REEL', w * 0.5, h * 0.095);
    ctx.font = '800 ' + Math.round(54 * s) + 'px "Noto Serif CJK SC", "Songti SC", Georgia, serif';
    ctx.fillStyle = 'rgba(31,26,23,' + headIn.toFixed(3) + ')';
    ctx.fillText('胶片画廊', w * 0.5, h * 0.145);
    var footIn = easeOut((prog - 0.30) / 0.36);
    ctx.font = '500 ' + Math.round(16 * s) + 'px "PingFang SC", "Noto Sans CJK SC", sans-serif';
    ctx.fillStyle = 'rgba(91,80,70,' + (0.85 * footIn).toFixed(3) + ')';
    ctx.fillText(imgState.ok ? '本地照片已注入 · 胶片颗粒质感' : '暖纸质感回退 · 支持本地照片注入', w * 0.5, h * 0.905);
    ctx.restore();
    var vig = ctx.createRadialGradient(w * 0.5, h * 0.48, Math.min(w, h) * 0.34, w * 0.5, h * 0.48, Math.max(w, h) * 0.78);
    vig.addColorStop(0, 'rgba(120,96,72,0)');
    vig.addColorStop(0.76, 'rgba(120,96,72,0.10)');
    vig.addColorStop(1, 'rgba(64,48,36,0.34)');
    ctx.fillStyle = vig;
    ctx.fillRect(0, 0, w, h);
    return 'OK';
  };
})();
</script>
</body>
</html>
""".trimIndent()

    /** Circular + column warm-gold audio spectrum driven by the 5th `audioRms` argument. */
    private val AUDIO_PULSE_SPECTRUM_HTML: String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>Abel Audio Pulse Spectrum</title>
<style>
html,body{margin:0;padding:0;overflow:hidden;width:100%;height:100%;background:#0E0D0C;}
#stage{position:fixed;left:0;top:0;width:100%;height:100%;display:block;background:#0E0D0C;}
</style>
</head>
<body>
<canvas id="stage"></canvas>
<script>
(function () {
  'use strict';
  var canvas = document.getElementById('stage');
  var ctx = canvas.getContext('2d');
  var clamp01 = function (v) { v = Number(v); if (!(v > 0)) return 0; return v > 1 ? 1 : v; };
  var easeOut = function (v) { v = clamp01(v); return 1 - Math.pow(1 - v, 3); };
  var seed = function (i) { var x = Math.sin(i * 127.1 + 311.7) * 43758.5453; return x - Math.floor(x); };
  window.__renderAt = function (tSec, progress, w, h, audioRms) {
    w = Math.max(1, Math.round(w || 720));
    h = Math.max(1, Math.round(h || 1280));
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
    var time = Number(tSec) || 0;
    var prog = clamp01(progress);
    var rms = clamp01(audioRms);
    var s = w / 720;
    ctx.clearRect(0, 0, w, h);
    var bg = ctx.createLinearGradient(0, 0, w, h);
    bg.addColorStop(0, '#0E0D0C');
    bg.addColorStop(0.5, '#1A1411');
    bg.addColorStop(1, '#0E0D0C');
    ctx.fillStyle = bg;
    ctx.fillRect(0, 0, w, h);
    var cx = w * 0.5;
    var cy = h * 0.40;
    var glow = ctx.createRadialGradient(cx, cy, 0, cx, cy, Math.max(w, h) * 0.62);
    glow.addColorStop(0, 'rgba(231,179,122,' + (0.22 + 0.16 * rms).toFixed(3) + ')');
    glow.addColorStop(0.45, 'rgba(228,132,98,0.08)');
    glow.addColorStop(1, 'rgba(14,13,12,0)');
    ctx.fillStyle = glow;
    ctx.fillRect(0, 0, w, h);
    var pulse = 1 + rms * 0.62 + Math.sin(time * 3.4) * 0.05;
    var baseR = w * 0.16;
    ctx.save();
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.font = '600 ' + Math.round(15 * s) + 'px "SFMono-Regular", Consolas, "Liberation Mono", monospace';
    ctx.fillStyle = 'rgba(228,132,98,' + (0.9 * easeOut(prog / 0.22)).toFixed(3) + ')';
    ctx.fillText('AUDIO PULSE SPECTRUM', cx, h * 0.135);
    ctx.restore();
    ctx.save();
    ctx.translate(cx, cy);
    ctx.rotate(-Math.PI / 2);
    var ticks = 72;
    for (var t = 0; t < ticks; t++) {
      var a0 = (t / ticks) * Math.PI * 2;
      var major = t % 6 === 0;
      var tr = w * (major ? 0.285 : 0.272);
      ctx.strokeStyle = 'rgba(248,244,238,' + (major ? 0.34 : 0.16).toFixed(3) + ')';
      ctx.lineWidth = Math.max(1, (major ? 2.2 : 1.2) * s);
      ctx.beginPath();
      ctx.moveTo(Math.cos(a0) * tr, Math.sin(a0) * tr);
      ctx.lineTo(Math.cos(a0) * (tr + (major ? 14 : 7) * s), Math.sin(a0) * (tr + (major ? 14 : 7) * s));
      ctx.stroke();
    }
    ctx.restore();
    ctx.save();
    ctx.translate(cx, cy);
    var bars = 48;
    for (var b = 0; b < bars; b++) {
      var ang = (b / bars) * Math.PI * 2 + time * 0.22;
      var wobble = 0.5 + 0.5 * Math.sin(b * 0.7 + time * 4.2);
      var energy = (0.22 + 0.68 * rms) * wobble + 0.12;
      var inner = baseR * 1.18;
      var outer = inner + w * 0.065 * energy * (0.75 + 0.5 * seed(b + 7));
      var ca = Math.cos(ang);
      var sa = Math.sin(ang);
      var grad = ctx.createLinearGradient(ca * inner, sa * inner, ca * outer, sa * outer);
      grad.addColorStop(0, 'rgba(228,132,98,0.92)');
      grad.addColorStop(1, 'rgba(248,232,204,0.95)');
      ctx.strokeStyle = grad;
      ctx.lineWidth = Math.max(2.2, (w * 0.014) * (0.8 + 0.3 * wobble));
      ctx.lineCap = 'round';
      ctx.beginPath();
      ctx.moveTo(ca * inner, sa * inner);
      ctx.lineTo(ca * outer, sa * outer);
      ctx.stroke();
    }
    ctx.lineCap = 'butt';
    ctx.restore();
    var orbR = baseR * pulse;
    var orb = ctx.createRadialGradient(cx - orbR * 0.24, cy - orbR * 0.28, 0, cx, cy, orbR);
    orb.addColorStop(0, 'rgba(248,244,238,0.95)');
    orb.addColorStop(0.42, 'rgba(231,179,122,0.88)');
    orb.addColorStop(0.82, 'rgba(228,132,98,0.72)');
    orb.addColorStop(1, 'rgba(228,132,98,0.10)');
    ctx.fillStyle = orb;
    ctx.beginPath();
    ctx.arc(cx, cy, orbR, 0, Math.PI * 2);
    ctx.fill();
    ctx.strokeStyle = 'rgba(248,244,238,0.52)';
    ctx.lineWidth = Math.max(1.4, 2 * s);
    ctx.beginPath();
    ctx.arc(cx, cy, orbR * 1.06, 0, Math.PI * 2);
    ctx.stroke();
    ctx.strokeStyle = 'rgba(228,132,98,0.9)';
    ctx.lineWidth = Math.max(2.4, 4.2 * s);
    ctx.beginPath();
    ctx.arc(cx, cy, w * 0.252, -Math.PI / 2, -Math.PI / 2 + Math.PI * 2 * prog);
    ctx.stroke();
    ctx.save();
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.font = '800 ' + Math.round(52 * s) + 'px Georgia, "Times New Roman", serif';
    ctx.fillStyle = '#F8F4EE';
    ctx.fillText(Math.round(rms * 100) + '%', cx, cy + 2 * s);
    ctx.font = '600 ' + Math.round(14 * s) + 'px "SFMono-Regular", Consolas, "Liberation Mono", monospace';
    ctx.fillStyle = 'rgba(27,20,17,0.78)';
    ctx.fillText('RMS', cx, cy + 40 * s);
    ctx.restore();
    var colCount = 26;
    var colBase = h * 0.86;
    var colSpan = w * 0.78;
    var colLeft = (w - colSpan) / 2;
    var colW = colSpan / colCount;
    for (var c = 0; c < colCount; c++) {
      var wave = 0.5 + 0.5 * Math.sin(c * 0.62 + time * 5.0);
      var level = clamp01(0.10 + (0.25 + 0.55 * rms) * wave);
      var bh = h * 0.115 * level * easeOut((prog - c * 0.006) / 0.3);
      var bx = colLeft + c * colW + colW * 0.18;
      var bw = colW * 0.64;
      var cg = ctx.createLinearGradient(0, colBase - bh, 0, colBase);
      cg.addColorStop(0, 'rgba(248,232,204,0.92)');
      cg.addColorStop(1, 'rgba(228,132,98,0.78)');
      ctx.fillStyle = cg;
      ctx.beginPath();
      ctx.moveTo(bx, colBase);
      ctx.lineTo(bx, colBase - bh + bw / 2);
      ctx.arc(bx + bw / 2, colBase - bh + bw / 2, bw / 2, Math.PI, 0);
      ctx.lineTo(bx + bw, colBase);
      ctx.closePath();
      ctx.fill();
    }
    ctx.strokeStyle = 'rgba(248,244,238,0.18)';
    ctx.lineWidth = Math.max(1, 1.4 * s);
    ctx.beginPath();
    ctx.moveTo(colLeft, colBase + 2 * s);
    ctx.lineTo(colLeft + colSpan, colBase + 2 * s);
    ctx.stroke();
    ctx.save();
    ctx.textAlign = 'center';
    ctx.font = '500 ' + Math.round(16 * s) + 'px "PingFang SC", "Noto Sans CJK SC", sans-serif';
    ctx.fillStyle = 'rgba(248,244,238,0.50)';
    ctx.fillText('环形声波 · 暖金律动 · 第五参数 audioRms 联动', w * 0.5, h * 0.935);
    ctx.restore();
    var vig = ctx.createRadialGradient(w * 0.5, h * 0.42, Math.min(w, h) * 0.28, w * 0.5, h * 0.42, Math.max(w, h) * 0.74);
    vig.addColorStop(0, 'rgba(14,13,12,0)');
    vig.addColorStop(0.74, 'rgba(14,13,12,0.20)');
    vig.addColorStop(1, 'rgba(14,13,12,0.68)');
    ctx.fillStyle = vig;
    ctx.fillRect(0, 0, w, h);
    return 'OK';
  };
})();
</script>
</body>
</html>
""".trimIndent()
}