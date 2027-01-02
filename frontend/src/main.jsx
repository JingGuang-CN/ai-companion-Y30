import React from "react";
import { createRoot } from "react-dom/client";
import App from "./App.jsx";
import { rpc } from "./core.js";

window.Y30 = {
  React,
  rpc: (method, params) => rpc(method, params),
};

createRoot(document.getElementById("root")).render(<App />);
