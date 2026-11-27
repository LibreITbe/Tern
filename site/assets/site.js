// Tern website: a lightbox for screenshots and the "on this page" highlight.
// Without JavaScript every screenshot is still a plain link to the full image.
(() => {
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
      },
      { rootMargin: "-20% 0px -60% 0px" },
    );
    for (const id of byId.keys()) {
      const el = document.getElementById(id);
      if (el) io.observe(el);
    }
  }
})();
