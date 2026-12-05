// Tern website: a lightbox for screenshots and the "on this page" highlight.
// Without JavaScript every screenshot is still a plain link to the full image.
(() => {
  // The menu bar gets its frosted background once the page scrolls (as on the home page).
  const nav = document.querySelector("header.nav");
  if (nav) {
    const onScroll = () => nav.classList.toggle("scrolled", window.scrollY > 12);
    addEventListener("scroll", onScroll, { passive: true });
    onScroll();
  }

  const box = document.querySelector("dialog.lightbox");
  if (box && typeof box.showModal === "function") {
    const img = box.querySelector("img");
    const cap = box.querySelector("figcaption");
    let list = [];
    let at = 0;

    const show = (i) => {
      at = (i + list.length) % list.length;
      const a = list[at];
      img.src = a.getAttribute("href");
      img.alt = a.dataset.caption || "";
      cap.textContent = a.dataset.caption || "";
      box.classList.toggle("single", list.length < 2);
    };

    document.addEventListener("click", (e) => {
      const a = e.target.closest("a[data-lightbox]");
      if (!a || e.ctrlKey || e.metaKey || e.shiftKey || e.button !== 0) return;
      e.preventDefault();
      const group = a.dataset.group;
      list = group ? [...document.querySelectorAll(`a[data-lightbox][data-group="${group}"]`)] : [a];
      show(list.indexOf(a));
      box.showModal();
      document.documentElement.classList.add("lb-open");
    });

    box.addEventListener("close", () => {
      document.documentElement.classList.remove("lb-open");
      img.removeAttribute("src");
    });
    box.querySelector(".lb-close").addEventListener("click", () => box.close());
    box.querySelector(".lb-prev").addEventListener("click", () => show(at - 1));
    box.querySelector(".lb-next").addEventListener("click", () => show(at + 1));
    // A click on the dark backdrop (not on the picture or a button) closes.
    box.addEventListener("click", (e) => {
      if (e.target === box || e.target.tagName === "FIGURE") box.close();
    });
    box.addEventListener("keydown", (e) => {
      if (e.key === "ArrowLeft") show(at - 1);
      else if (e.key === "ArrowRight") show(at + 1);
    });
    let x0 = null;
    box.addEventListener("touchstart", (e) => (x0 = e.touches[0].clientX), { passive: true });
    box.addEventListener("touchend", (e) => {
      if (x0 === null) return;
      const dx = e.changedTouches[0].clientX - x0;
      if (Math.abs(dx) > 50) show(at + (dx < 0 ? 1 : -1));
      x0 = null;
    });
  }

  const still = window.matchMedia("(prefers-reduced-motion: reduce)").matches;

  // Feature tour: highlight the section being read.
  const links = [...document.querySelectorAll(".toc a")];
  if (links.length && "IntersectionObserver" in window) {
    const byId = new Map(links.map((a) => [a.hash.slice(1), a]));
    const seen = new Set();
    const io = new IntersectionObserver(
      (entries) => {
        for (const en of entries) en.isIntersecting ? seen.add(en.target.id) : seen.delete(en.target.id);
        const first = [...byId.keys()].find((id) => seen.has(id));
        for (const [id, a] of byId) a.classList.toggle("active", id === first);
        // Keep the highlighted entry visible in a list that scrolls on its own.
        const active = first && byId.get(first);
        const toc = active && active.closest(".toc");
        if (toc && toc.scrollHeight > toc.clientHeight) {
          const top = active.offsetTop - toc.offsetTop;
          if (top < toc.scrollTop || top + active.offsetHeight > toc.scrollTop + toc.clientHeight)
            toc.scrollTo({ top: top - toc.clientHeight / 3, behavior: still ? "auto" : "smooth" });
        }
      },
      { rootMargin: "-20% 0px -60% 0px" },
    );
    for (const id of byId.keys()) {
      const el = document.getElementById(id);
      if (el) io.observe(el);
    }
  }

  // Hero: switch the screenshot between looks, light and dark.
  const sw = document.querySelector(".switcher");
  const heroA = document.querySelector(".hero-shot .frame");
  if (sw && heroA) {
    sw.hidden = false;
    const base = sw.dataset.base;
    let look = "business";
    let mode = "dark";
    const modeBtn = sw.querySelector(".mode");
    const name = () => (look === "business" && mode === "dark" ? "hero" : `look-${look}-${mode}`);
    const apply = () => {
      const n = name();
      const cur = heroA.querySelector("img:not(.next)");
      const next = cur.cloneNode();
      next.className = "next";
      next.removeAttribute("fetchpriority");
      next.srcset = `${base}t/${n}.webp 960w, ${base}${n}.webp 1720w`;
      next.src = `${base}t/${n}.webp`;
      heroA.href = `${base}${n}.webp`;
      const label = sw.querySelector(`[data-look="${look}"]`).textContent;
      heroA.dataset.caption = `${label}, ${(mode === "dark" ? sw.dataset.dark : sw.dataset.light).toLowerCase()}`;
      for (const old of heroA.querySelectorAll("img.next")) old.remove();
      heroA.append(next);
      next.decode().catch(() => {}).then(() => {
        requestAnimationFrame(() => next.classList.add("on"));
        setTimeout(() => {
          if (!next.isConnected) return;
          cur.srcset = next.srcset;
          cur.src = next.src;
          next.remove();
        }, still ? 0 : 480);
      });
      modeBtn.dataset.mode = mode;
      modeBtn.setAttribute("aria-label", mode === "dark" ? sw.dataset.light : sw.dataset.dark);
      modeBtn.title = modeBtn.getAttribute("aria-label");
    };
    for (const b of sw.querySelectorAll("[data-look]")) {
      b.addEventListener("click", () => {
        look = b.dataset.look;
        for (const o of sw.querySelectorAll("[data-look]")) o.setAttribute("aria-pressed", String(o === b));
        apply();
      });
    }
    modeBtn.title = modeBtn.getAttribute("aria-label");
    modeBtn.addEventListener("click", () => {
      mode = mode === "dark" ? "light" : "dark";
      apply();
    });
  }

  if (!still) {
    // Hero: the window starts tilted back and straightens as the page scrolls; the cards drift.
    const stage = document.querySelector(".stage");
    const win = stage && stage.querySelector(".window");
    if (stage && win) {
      let queued = false;
      const update = () => {
        queued = false;
        const p = Math.min(Math.max(window.scrollY / 520, 0), 1);
        win.style.setProperty("--tilt", `${(1 - p) * 11}deg`);
        stage.style.setProperty("--p", p.toFixed(3));
      };
      window.addEventListener("scroll", () => {
        if (!queued) (queued = true), requestAnimationFrame(update);
      }, { passive: true });
      update();
    }

    // Reveal what's below the fold as it scrolls into view (what's already visible stays as is).
    if ("IntersectionObserver" in window) {
      const items = document.querySelectorAll(
        ".stats-row > div, .pillar, .tile, .looks-strip .shot, .split > *, .shots .shot, .group h2, .cards2 > *, .band .wrap, .final .wrap",
      );
      const seen = new IntersectionObserver(
        (entries) => {
          for (const en of entries) {
            if (!en.isIntersecting) continue;
            en.target.classList.add("in");
            seen.unobserve(en.target);
          }
        },
        { rootMargin: "0px 0px -8% 0px" },
      );
      const fold = window.innerHeight;
      const index = new Map();
      for (const el of items) {
        if (el.getBoundingClientRect().top < fold) continue;
        const n = index.get(el.parentElement) ?? 0;
        index.set(el.parentElement, n + 1);
        el.style.setProperty("--i", String(n % 4));
        el.classList.add("reveal");
        seen.observe(el);
      }
    }

    // A soft light that follows the pointer on cards.
    for (const card of document.querySelectorAll(".tile, .pillar")) {
      card.addEventListener("pointermove", (e) => {
        const r = card.getBoundingClientRect();
        card.style.setProperty("--mx", `${e.clientX - r.left}px`);
        card.style.setProperty("--my", `${e.clientY - r.top}px`);
      });
    }
  }

  // Download page: the card for this system stands out ("Your system").
  {
    const ua = navigator.userAgent;
    const os = /Android/i.test(ua) ? "android" : /Windows/i.test(ua) ? "windows" : /Linux|X11/i.test(ua) ? "linux" : null;
    const card = os && document.querySelector(`.card[data-os="${os}"]`);
    if (card) {
      card.classList.add("mine");
      card.dataset.mine = document.documentElement.lang === "nl" ? "Jouw systeem" : "Your system";
    }
  }
})();
