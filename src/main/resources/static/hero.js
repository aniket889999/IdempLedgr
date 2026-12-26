"use strict";

/**
 * The moving background of the landing page. Payments flow into the ledger, wait in amber while the bank
 * is silent, and leave in green once it answers. The card in the middle follows the same clock.
 */
const HERO_PHASES = [["PENDING", 4], ["UNKNOWN", 5.5], ["PAID", 4.5]];

function startHero(canvas, card, onPhase) {
  const paint = canvas.getContext("2d");
  const still = matchMedia("(prefers-reduced-motion: reduce)").matches;
  const cycle = HERO_PHASES.reduce((total, [, seconds]) => total + seconds, 0);
  const BLUE = [122, 162, 255], AMBER = [243, 176, 61], GREEN = [92, 214, 158];
  let width, height, narrow, lanes = [], payments = [], lights = [];
  let time = 0, before = null, phase = null, frame = 0, paused = false, visible = true;

  const mix = (from, to, part) => from.map((value, index) => Math.round(value + (to[index] - value) * part));
  const colour = ([red, green, blue], alpha) => `rgba(${red},${green},${blue},${alpha})`;
  const along = ([a, b, c, d], t) => {
    const u = 1 - t;
    return [0, 1].map(i => u * u * u * a[i] + 3 * u * u * t * b[i] + 3 * u * t * t * c[i] + t * t * t * d[i]);
  };

  // One soft round light, drawn once and reused.
  const glow = document.createElement("canvas");
  glow.width = glow.height = 128;
  const glowPaint = glow.getContext("2d");
  const fade = glowPaint.createRadialGradient(64, 64, 0, 64, 64, 64);
  fade.addColorStop(0, "rgba(110,150,255,.55)");
  fade.addColorStop(.6, "rgba(90,130,250,.22)");
  fade.addColorStop(1, "rgba(80,120,240,0)");
  glowPaint.fillStyle = fade;
  glowPaint.fillRect(0, 0, 128, 128);

  function measure() {
    const box = canvas.getBoundingClientRect(), middle = card.getBoundingClientRect();
    if (!box.width) return;
    const scale = Math.min(devicePixelRatio || 1, 2);
    width = box.width;
    height = box.height;
    canvas.width = width * scale;
    canvas.height = height * scale;
    paint.setTransform(scale, 0, 0, scale, 0, 0);
    const left = middle.left - box.left, right = left + middle.width, top = middle.top - box.top, bottom = top + middle.height;
    narrow = left < 90;
    const count = narrow ? 9 : 17;
    lanes = Array.from({ length: count }, (_, index) => {
      const part = (index + .5) / count;
      if (narrow) {
        const far = width * (part * 1.3 - .15), near = left + 20 + (middle.width - 40) * part;
        return { into: [[far, -20], [far, top * .5], [near, top * .6], [near, top]],
          out: [[near, bottom], [near, bottom + 20], [far, height - 20], [far, height + 20]] };
      }
      const far = height * (part * 1.1 - .08), near = top + 26 + (middle.height - 52) * part, bend = left * .55;
      return { into: [[-30, far], [bend, far], [left - bend, near], [left, near]],
        out: [[right, near], [right + bend, near], [width - bend, far], [width + 30, far]] };
    });
    if (payments.length !== count * 5) {
      payments = Array.from({ length: count * 5 }, (_, index) => ({ lane: index % count, leaving: index % 2 === 1,
        at: Math.random(), speed: .15 + Math.random() * .12, size: 1.5 + Math.random() * 1.6, held: 0 }));
      lights = Array.from({ length: 12 }, () => ({ x: Math.random(), y: Math.random(), size: 70 + Math.random() * 190,
        drift: .1 + Math.random() * .25, turn: Math.random() * 6 }));
    }
    if (still || paused) draw();
  }

  function phaseNow() {
    let left = time % cycle;
    for (const [name, seconds] of HERO_PHASES) {
      if (left < seconds) return name;
      left -= seconds;
    }
  }

  function step(seconds) {
    time += seconds;
    const now = phaseNow();
    if (now !== phase) onPhase(phase = now);
    const silent = phase === "UNKNOWN";
    // Payments wait behind each other, the first one closest to the ledger.
    const queue = lanes.map(() => 0);
    payments.sort((a, b) => b.at - a.at);
    for (const payment of payments) {
      let next = payment.at + payment.speed * seconds;
      if (payment.leaving) {
        if (next > 1) { payment.leaving = false; next = 0; }
        payment.held = 0;
      } else {
        const stop = .985 - queue[payment.lane] * (narrow ? .06 : .05);
        if (silent && next >= stop) {
          next = Math.max(payment.at, stop);
          queue[payment.lane]++;
          payment.held = Math.min(1, payment.held + seconds * 2);
        } else if (next > 1) { payment.leaving = true; next = 0; }
      }
      payment.at = next;
    }
  }

  function draw() {
    paint.clearRect(0, 0, width, height);
    paint.globalCompositeOperation = "lighter";
    for (const light of lights) {
      const x = light.x * width + Math.sin(time * light.drift + light.turn) * 60;
      const y = light.y * height + Math.cos(time * light.drift * .8 + light.turn) * 45;
      paint.globalAlpha = .3 + .14 * Math.sin(time * light.drift * 2 + light.turn);
      paint.drawImage(glow, x - light.size, y - light.size, light.size * 2, light.size * 2);
    }
    // On a phone the lanes run behind the words, so they stay faint.
    const strength = narrow ? .4 : 1;
    paint.globalAlpha = 1;
    paint.lineWidth = 1;
    paint.strokeStyle = colour(BLUE, .11 * strength);
    for (const lane of lanes) for (const [a, b, c, d] of [lane.into, lane.out]) {
      paint.beginPath();
      paint.moveTo(...a);
      paint.bezierCurveTo(...b, ...c, ...d);
      paint.stroke();
    }
    paint.lineCap = "round";
    for (const payment of payments) {
      const path = payment.leaving ? lanes[payment.lane].out : lanes[payment.lane].into;
      const tone = payment.leaving ? GREEN : mix(BLUE, AMBER, payment.held);
      const tail = .09 * (1 - payment.held);
      const [x, y] = along(path, payment.at);
      for (let part = 0; part < 6 && tail > .005; part++) {
        paint.beginPath();
        paint.moveTo(...along(path, Math.max(0, payment.at - tail * part / 6)));
        paint.lineTo(...along(path, Math.max(0, payment.at - tail * (part + 1) / 6)));
        paint.strokeStyle = colour(tone, .5 * strength * (1 - part / 6));
        paint.lineWidth = payment.size;
        paint.stroke();
      }
      const size = payment.size * (1 + payment.held * .5);
      paint.fillStyle = colour(tone, .16 * strength);
      paint.beginPath(); paint.arc(x, y, size * 3.4, 0, 7); paint.fill();
      paint.fillStyle = colour(tone, .95 * strength);
      paint.beginPath(); paint.arc(x, y, size, 0, 7); paint.fill();
    }
    paint.globalCompositeOperation = "source-over";
  }

  function tick(now) {
    // A hidden tab stops the clock. Never jump ahead when it comes back.
    step(before === null ? 0 : Math.min(.05, (now - before) / 1000));
    before = now;
    draw();
    frame = requestAnimationFrame(tick);
  }

  function run() {
    cancelAnimationFrame(frame);
    before = null;
    if (!still && !paused && visible) frame = requestAnimationFrame(tick);
  }

  const resized = new ResizeObserver(measure);
  resized.observe(canvas);
  resized.observe(card);
  const seen = new IntersectionObserver(([entry]) => { visible = entry.isIntersecting; run(); });
  seen.observe(canvas);
  measure();
  // Start in the middle of the story, so the first look already shows payments on both sides.
  if (still) { for (let i = 0; i < 160; i++) step(.05); draw(); } else step(0);
  run();

  return {
    still,
    pause(value) { paused = value; run(); },
    stop() { cancelAnimationFrame(frame); resized.disconnect(); seen.disconnect(); }
  };
}
