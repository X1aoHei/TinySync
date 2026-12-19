import { createApp } from "vue";
import "./style.css";
import App from "./App.vue";
import MirrorWindow from "./components/MirrorWindow.vue";

const isMirrorView = new URLSearchParams(window.location.search).get("view") === "mirror";
createApp(isMirrorView ? MirrorWindow : App).mount("#app");
