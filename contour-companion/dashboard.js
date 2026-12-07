for (const button of document.querySelectorAll("[data-copy]")) {
  button.addEventListener("click", async () => {
    const field = document.getElementById(button.dataset.copy);
    field.focus();
    field.select();
    try {
      await navigator.clipboard.writeText(field.value);
      button.textContent = "Copied";
    } catch {
      button.textContent = "Selected · press Ctrl+C";
    }
  });
}
for (const form of document.querySelectorAll("[data-confirm]")) {
  form.addEventListener("submit", (event) => {
    if (!window.confirm(form.dataset.confirm)) event.preventDefault();
  });
}
for (const button of document.querySelectorAll("[data-address]")) {
  button.addEventListener("click", () => {
    const address = document.getElementById("address");
    address.value = button.dataset.address;
    address.focus();
  });
}
const zoomQr = document.querySelector("[data-show-qr]");
if (zoomQr) {
  zoomQr.addEventListener("click", () => {
    const dialog = document.getElementById("pair-qr-dialog");
    dialog.querySelector("img").src = zoomQr.querySelector("img").src;
    dialog.showModal();
  });
}

const driverBox = document.querySelector("[data-driver-progress]");
if (driverBox) {
  const label = driverBox.querySelector("[data-driver-message]");
  const bar = driverBox.querySelector("progress");
  const button = document.getElementById("driver-install-button");
  const engine = document.getElementById("processing-engine-status");
  async function updateDriverProgress() {
    try {
      const response = await fetch(driverBox.dataset.driverProgress, {cache: "no-store"});
      if (!response.ok) return;
      const status = await response.json();
      const active = ["download", "verify", "installer"].includes(status.phase);
      driverBox.hidden = !status.phase;
      bar.hidden = status.phase !== "download";
      if (button) {
        button.disabled = active || status.phase === "done";
        button.textContent = active ? "NVIDIA update in progress…" : button.dataset.title;
      }
      if (active) engine.textContent = "Paused for NVIDIA update";
      if (status.phase === "done" || status.phase === "error") engine.textContent = engine.dataset.colmap;
      let message = status.message;
      if (status.phase === "download") {
        const received = Math.round(status.downloaded / 1000000);
        const total = Math.round(status.total / 1000000);
        message = total > 0 ? `Downloading NVIDIA driver · ${received} of ${total} MB` : "Downloading NVIDIA driver…";
        if (total > 0) bar.value = status.downloaded * 100 / status.total;
        else bar.removeAttribute("value");
      } else if (status.phase === "verify") {
        message = "Verifying the NVIDIA installer’s signature…";
      } else if (status.phase === "installer") {
        message = "NVIDIA installer is open or waiting for Windows approval.";
      }
      if (label.textContent !== message) label.textContent = message;
    } catch {
      // A disconnected dashboard can recover on the next poll.
    } finally {
      setTimeout(updateDriverProgress, 2000);
    }
  }
  updateDriverProgress();
}

const appUpdates = document.querySelector("[data-app-updates]");
if (appUpdates) {
  const message = appUpdates.querySelector("[data-app-update-message]");
  const offer = appUpdates.querySelector("[data-app-update-install]");
  async function refreshAppUpdates() {
    try {
      const response = await fetch(appUpdates.dataset.appUpdates, {cache: "no-store"});
      if (!response.ok) return;
      const status = await response.json();
      if (message.textContent !== status.status) message.textContent = status.status;
      offer.hidden = !status.available || status.working;
      if (status.available) offer.querySelector("button").textContent = `Install ${status.available}`;
    } catch {
      // The dashboard may disconnect while Companion restarts.
    } finally {
      setTimeout(refreshAppUpdates, 4000);
    }
  }
  refreshAppUpdates();
}
