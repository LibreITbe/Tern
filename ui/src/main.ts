import "./compact.svelte";
import { mount } from "svelte";
import App from "./App.svelte";
import "./app.css";
import { loadPrefs } from "./prefs.svelte";

const target = document.getElementById("app");
if (!target) throw new Error("#app element missing");

// Apply theme/accent before the first paint of the real UI.
// (No top-level await: the WebKitGTK build target doesn't allow it.)
void loadPrefs().then(() => mount(App, { target }));
