#!/usr/bin/env python3
"""GTK companion for Pocket Drop."""
import argparse
import io
import os
import subprocess
import sys
import threading
from pathlib import Path
from urllib.parse import unquote, urlsplit
import mimetypes

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / ".local" / "vendor" / "python"))

import gi
import qrcode

gi.require_version("Gtk", "3.0")
gi.require_version("Gdk", "3.0")
from gi.repository import Gdk, GdkPixbuf, GLib, Gtk

from drop_server import DropServer, DropStore, PORT, local_ip

CSS = b"""
window { background: #121725; color: #f4f6ff; }
headerbar, .titlebar { background-image: none; background-color: #1d2538; color: #f4f6ff; }
headerbar .title, .titlebar .title { font-size: 16px; font-weight: bold; color: #f4f6ff; }
label { color: #f4f6ff; }
.eyebrow { color: #a7f2d3; font-size: 11px; font-weight: bold; letter-spacing: 1.8px; }
.title { font-size: 30px; font-weight: 900; }
.section { font-size: 19px; font-weight: 800; }
.muted { color: #afb7d0; }
.panel { background: #1d2538; border: 1px solid #333e58; border-radius: 18px; padding: 17px; }
.drop { background: #242d47; border: 1px dashed #878ecb; border-radius: 13px; padding: 6px; }
button { background-image: none; background-color: #323f61; border: 0; color: #f4f6ff;
    border-radius: 9px; padding: 7px 12px; }
button:hover { background-color: #414f75; }
button.primary { background-color: #a7f2d3; color: #142722; }
button.primary label { color: #142722; font-weight: bold; }
button.primary:hover { background-color: #c2ffe7; }
textview, textview text { background: #121725; color: #f4f6ff; }
entry { background: #121725; color: #f4f6ff; border-color: #485474; border-radius: 9px; padding: 8px; }
"""


def add_class(widget, name):
    widget.get_style_context().add_class(name)
    return widget


def label(text, style=None):
    widget = Gtk.Label(label=text, xalign=0)
    if style:
        add_class(widget, style)
    return widget


def button(text, callback, style=None):
    widget = Gtk.Button(label=text)
    widget.connect("clicked", lambda _: callback())
    if style:
        add_class(widget, style)
    return widget


def panel():
    return add_class(Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10), "panel")


class PairWindow(Gtk.Window):
    def __init__(self, store):
        super().__init__(title="Pocket Drop")
        self.store = store
        self.set_default_size(850, 620)
        self.set_border_width(24)
        self.connect("destroy", Gtk.main_quit)
        self.qr_code = None
        self.rendered = None
        self.paired = None
        self.body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=13)
        self.add(self.body)

        header = Gtk.Box(spacing=8)
        title = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=1)
        title.pack_start(label("LOCAL TRANSFER", "eyebrow"), False, False, 0)
        title.pack_start(label("Pocket Drop", "title"), False, False, 0)
        header.pack_start(title, True, True, 0)
        header.pack_end(button("Open Downloads", self.open_downloads), False, False, 0)
        self.body.pack_start(header, False, False, 0)
        self.status = label("Ready on " + store.host + ":" + str(store.port), "muted")
        self.body.pack_start(self.status, False, False, 0)
        self.status.set_line_wrap(True)

        columns = Gtk.Box(spacing=14, homogeneous=True)
        self.body.pack_start(columns, True, True, 0)
        send = panel()
        pairing = panel()
        columns.pack_start(send, True, True, 0)
        columns.pack_start(pairing, True, True, 0)

        send.pack_start(label("Send to device", "section"), False, False, 0)
        self.recipient = Gtk.ComboBoxText()
        self.recipient.connect("changed", lambda _: self.update_device_controls())
        send.pack_start(self.recipient, False, False, 0)
        drop = add_class(Gtk.EventBox(), "drop")
        drop.add(button("Choose files or drop them here", self.choose_files))
        drop.drag_dest_set(Gtk.DestDefaults.ALL, [Gtk.TargetEntry.new("text/uri-list", 0, 0)], Gdk.DragAction.COPY)
        drop.connect("drag-data-received", self.dropped)
        send.pack_start(drop, False, False, 0)
        self.text = Gtk.TextView()
        self.text.set_wrap_mode(Gtk.WrapMode.WORD_CHAR)
        self.text.set_left_margin(10)
        self.text.set_right_margin(10)
        self.text.set_top_margin(8)
        self.text.set_bottom_margin(8)
        editor = Gtk.ScrolledWindow()
        editor.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        editor.set_min_content_height(75)
        editor.set_max_content_height(105)
        editor.add(self.text)
        self.text.set_tooltip_text("Paste a link or text")
        overlay = Gtk.Overlay()
        overlay.add(editor)
        placeholder = label("Paste a link or text", "muted")
        placeholder.set_halign(Gtk.Align.START)
        placeholder.set_valign(Gtk.Align.START)
        placeholder.set_margin_start(10)
        placeholder.set_margin_top(8)
        overlay.add_overlay(placeholder)
        overlay.set_overlay_pass_through(placeholder, True)
        placeholder.set_no_show_all(True)
        placeholder.show()
        self.text.get_buffer().connect("changed", lambda buffer:
            placeholder.set_visible(buffer.get_char_count() == 0))
        send.pack_start(overlay, False, False, 0)
        send.pack_start(button("Send text", self.queue_text, "primary"), False, False, 0)
        self.queued = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6)
        send.pack_start(self.queued, False, False, 0)

        pairing.pack_start(label("Paired devices", "section"), False, False, 0)
        self.device = label("", "muted")
        self.device.set_line_wrap(True)
        pairing.pack_start(self.device, False, False, 0)
        self.qr = Gtk.Image()
        pairing.pack_start(self.qr, False, False, 0)
        tools = Gtk.Box(spacing=7)
        tools.pack_start(button("New QR", self.new_qr), False, False, 0)
        self.copy_code = button("Copy code", lambda: self.copy(self.qr_code))
        tools.pack_start(self.copy_code, False, False, 0)
        self.forget = button("Unpair selected device", self.unpair)
        tools.pack_end(self.forget, False, False, 0)
        pairing.pack_start(tools, False, False, 0)
        explanation = label("QR invites last 5 minutes. Paired devices stay connected until unpaired.", "muted")
        explanation.set_line_wrap(True)
        pairing.pack_start(explanation, False, False, 0)

        activity = panel()
        activity.pack_start(label("Recent activity", "section"), False, False, 0)
        self.activity = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=7)
        area = Gtk.ScrolledWindow()
        area.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        area.set_min_content_height(180)
        area.add(self.activity)
        activity.pack_start(area, True, True, 0)
        self.body.pack_start(activity, True, True, 0)
        if not store.devices():
            self.new_qr()
        self.refresh()
        GLib.timeout_add(1200, self.refresh)

    def copy(self, text):
        if text:
            Gtk.Clipboard.get(Gdk.SELECTION_CLIPBOARD).set_text(text, -1)
            self.status.set_text("Copied to clipboard.")

    def new_qr(self):
        self.qr_code = self.store.make_pairing()
        code = qrcode.QRCode(border=4, error_correction=qrcode.constants.ERROR_CORRECT_M)
        code.add_data(self.qr_code)
        matrix = code.get_matrix()
        cell = max(1, 230 // len(matrix))
        side = len(matrix) * cell
        pixels = b"".join(
            b"".join((b"\x08\x0c\x16" if bit else b"\xff\xff\xff") * cell for bit in row) * cell
            for row in matrix
        )
        image = GdkPixbuf.Pixbuf.new_from_bytes(GLib.Bytes.new(pixels), GdkPixbuf.Colorspace.RGB,
            False, 8, side, side, side * 3)
        self.qr.set_from_pixbuf(image)
        self.qr.show()
        self.copy_code.set_sensitive(True)

    def unpair(self):
        identifier = self.selected()
        if identifier is None:
            return
        name = self.device_name(identifier)
        dialog = Gtk.MessageDialog(transient_for=self, modal=True,
            message_type=Gtk.MessageType.QUESTION, text=f"Unpair {name}?")
        dialog.format_secondary_text("This device must scan a new QR to reconnect. Other devices will keep their pairings.")
        dialog.add_buttons("Cancel", Gtk.ResponseType.CANCEL, "Unpair", Gtk.ResponseType.OK)
        result = dialog.run()
        dialog.destroy()
        if result != Gtk.ResponseType.OK:
            return
        self.store.disconnect(identifier)
        self.status.set_text(f"Unpaired {name}.")
        self.refresh()

    def selected(self):
        identifier = self.recipient.get_active_id()
        return identifier if self.paired and identifier in self.paired else None

    def device_name(self, identifier):
        name = (self.paired or {}).get(identifier)
        if name is None:
            return "Unpaired device"
        if list(self.paired.values()).count(name) > 1:
            return f"{name} · {identifier[:4]}"
        return name

    def update_device_controls(self):
        self.forget.set_sensitive(self.selected() is not None)

    def open_downloads(self):
        subprocess.Popen(["xdg-open", str(self.store.downloads)])

    def refresh(self):
        if self.qr_code and not self.store.invite_open():
            self.qr_code = None
            self.qr.clear()
        self.copy_code.set_sensitive(bool(self.qr_code))
        devices = self.store.devices()
        if devices != self.paired:
            previous = self.selected() if len(self.paired or {}) > 1 else None
            self.paired = devices
            self.recipient.remove_all()
            self.recipient.append("pick", "Choose a paired device" if devices else "No paired devices")
            for identifier in devices:
                self.recipient.append(identifier, self.device_name(identifier))
            selection = next(iter(devices)) if len(devices) == 1 else previous
            self.recipient.set_active_id(selection if selection in devices else "pick")
            self.device.set_text(
                f"{len(devices)} paired. Use New QR to add another or the device selector to unpair."
                if devices else "Open Pocket Drop on the phone and tap Scan QR."
            )
            self.rendered = None
        self.qr.set_visible(bool(self.qr_code))
        items, events = self.store.outgoing(), self.store.events()
        if self.rendered == (items, events):
            return True
        self.rendered = (items, events)
        for target in (self.queued, self.activity):
            for child in target.get_children():
                child.destroy()
        if not items:
            self.queued.pack_start(label("Nothing waiting yet.", "muted"), False, False, 0)
        for item in items[:5]:
            row = Gtk.Box(spacing=7)
            name = label(item["name"] + "  ·  " + self.device_name(item["recipient"]))
            name.set_ellipsize(3)
            row.pack_start(name, True, True, 0)
            row.pack_end(button("Cancel", lambda key=item["id"]: self.cancel(key)), False, False, 0)
            self.queued.pack_start(row, False, False, 0)
        if len(items) > 5:
            self.queued.pack_start(label(f"{len(items) - 5} more waiting", "muted"), False, False, 0)
        if not events:
            self.activity.pack_start(label("Transfers will show up here.", "muted"), False, False, 0)
        for event in events:
            if event["kind"] == "text" and ("text" in event or "text_id" in event):
                self.activity.pack_start(self.text_card(event), False, False, 0)
                continue
            row = Gtk.Box(spacing=7)
            direction = ("From " if event["direction"] == "received" else "To ") + event.get("device", "phone")
            name = label(direction + "  ·  " + event["title"])
            name.set_ellipsize(3)
            row.pack_start(name, True, True, 0)
            self.activity.pack_start(row, False, False, 0)
        self.queued.show_all()
        self.activity.show_all()
        return True

    def text_card(self, event):
        card = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=5)
        header = Gtk.Box(spacing=7)
        header.pack_start(label("From " + event.get("device", "phone"), "muted"), True, True, 0)
        copy = Gtk.Button()
        copy.set_image(Gtk.Image.new_from_icon_name("edit-copy-symbolic", Gtk.IconSize.BUTTON))
        copy.set_tooltip_text("Copy full text")
        copy.get_accessible().set_name("Copy full text")
        copy.connect("clicked", lambda _: self.copy_event(event))
        header.pack_end(copy, False, False, 0)
        card.pack_start(header, False, False, 0)
        try:
            prefix = self.store.text_content(event, 601)
        except (OSError, ValueError):
            card.pack_start(label("Text is unavailable.", "muted"), False, False, 0)
            copy.set_sensitive(False)
            return card
        preview = label(prefix[:600] + ("…" if len(prefix) > 600 else ""))
        preview.set_line_wrap(True)
        preview.set_line_wrap_mode(2)
        preview.set_max_width_chars(65)
        preview.set_lines(5)
        preview.set_ellipsize(3)
        card.pack_start(preview, False, False, 0)
        if len(prefix) > 600 or prefix.count("\n") > 4:
            expand = button("Show more", lambda: self.expand_text(event))
            expand.set_halign(Gtk.Align.START)
            card.pack_start(expand, False, False, 0)
        return card

    def copy_event(self, event):
        try:
            self.copy(self.store.text_content(event))
        except (OSError, ValueError, MemoryError) as error:
            self.status.set_text("Could not copy this text: " + str(error))

    def expand_text(self, event):
        dialog = Gtk.Dialog(title="Received text", transient_for=self, modal=True)
        dialog.set_default_size(590, 440)
        dialog.add_buttons("Copy", Gtk.ResponseType.APPLY, "Close", Gtk.ResponseType.CLOSE)
        area = Gtk.ScrolledWindow()
        area.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        view = Gtk.TextView()
        view.set_editable(False)
        view.set_wrap_mode(Gtk.WrapMode.WORD_CHAR)
        view.set_left_margin(14)
        view.set_right_margin(14)
        view.set_top_margin(12)
        view.set_bottom_margin(12)
        area.add(view)
        box = dialog.get_content_area()
        box.pack_start(area, True, True, 0)
        load = Gtk.Button(label="Show more")
        box.pack_start(load, False, False, 0)
        displayed = 0

        def more(*_):
            nonlocal displayed
            try:
                # Read only as much as the user has requested. Clipboard always uses the full body.
                contents = self.store.text_content(event, displayed + 16385)
                chunk = contents[displayed:displayed + 16384]
                buffer = view.get_buffer()
                buffer.insert(buffer.get_end_iter(), chunk)
                displayed += len(chunk)
                load.set_visible(len(contents) > displayed)
            except (OSError, ValueError) as error:
                load.set_label(str(error))
                load.set_sensitive(False)

        load.connect("clicked", more)
        dialog.show_all()
        more()
        while dialog.run() == Gtk.ResponseType.APPLY:
            self.copy_event(event)
        dialog.destroy()

    def cancel(self, key):
        self.store.remove(key)
        self.refresh()

    def queue_text(self):
        buffer = self.text.get_buffer()
        text = buffer.get_text(*buffer.get_bounds(), True)
        if not text.strip():
            return
        recipient = self.selected()
        if recipient is None:
            self.status.set_text("Choose the device to send to.")
            return
        data = text.encode("utf-8")
        try:
            self.store.enqueue(io.BytesIO(data), "Text from Ubuntu", "text/plain", len(data), "text", recipient)
        except (ValueError, OSError) as error:
            self.status.set_text(str(error))
            return
        self.text.get_buffer().set_text("")
        self.status.set_text("Text queued. Open Pocket Drop on the phone to receive it.")
        self.refresh()

    def choose_files(self):
        dialog = Gtk.FileChooserDialog(title="Send files", parent=self, action=Gtk.FileChooserAction.OPEN)
        dialog.add_buttons("Cancel", Gtk.ResponseType.CANCEL, "Queue files", Gtk.ResponseType.OK)
        dialog.set_select_multiple(True)
        result = dialog.run()
        files = dialog.get_filenames()
        dialog.destroy()
        if result == Gtk.ResponseType.OK:
            self.queue_files(files)

    def dropped(self, _widget, context, _x, _y, selection, _info, stamp):
        paths = []
        for uri in selection.get_uris() or ():
            parsed = urlsplit(uri)
            if parsed.scheme == "file" and parsed.netloc in ("", "localhost"):
                paths.append(unquote(parsed.path))
        context.finish(bool(paths), False, stamp)
        if paths:
            self.queue_files(paths)

    def queue_files(self, paths):
        recipient = self.selected()
        if recipient is None:
            self.status.set_text("Choose the device to send to.")
            return
        self.status.set_text("Preparing files…")

        def task():
            sent = 0
            failures = []
            for path in map(Path, paths):
                try:
                    if not path.is_file():
                        raise ValueError("Choose a file, not a folder.")
                    mime = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
                    with path.open("rb") as source:
                        self.store.enqueue(source, path.name, mime, os.fstat(source.fileno()).st_size, "file", recipient)
                    sent += 1
                except (ValueError, OSError) as error:
                    failures.append(f"{path.name}: {error}")
            message = f"{sent} file(s) queued." + (" " + " ".join(failures) if failures else "")
            GLib.idle_add(self.display_result, message)

        threading.Thread(target=task, daemon=True).start()

    def display_result(self, message):
        self.status.set_text(message)
        self.refresh()
        return False


def main():
    parser = argparse.ArgumentParser(description="Send files and text between Ubuntu and Android over local Wi-Fi.")
    parser.add_argument("--bind", help="LAN IPv4 address (defaults to the current default interface)")
    parser.add_argument("--port", type=int, default=PORT)
    parser.add_argument("--downloads", type=Path, help="Folder for received files")
    args = parser.parse_args()
    base = Path(os.environ.get("XDG_DATA_HOME", Path.home() / ".local" / "share"))
    downloads = args.downloads or Path(subprocess.run(
        ["xdg-user-dir", "DOWNLOAD"], text=True, capture_output=True, check=True
    ).stdout.strip() or Path.home() / "Downloads")
    try:
        store = DropStore(base / "pocket-drop", downloads, args.bind or local_ip(), args.port)
        server = DropServer(store)
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"Pocket Drop could not start: {error}\n")
    threading.Thread(target=server.serve_forever, daemon=True).start()
    settings = Gtk.Settings.get_default()
    settings.set_property("gtk-theme-name", "Adwaita")
    settings.set_property("gtk-application-prefer-dark-theme", True)
    css = Gtk.CssProvider()
    css.load_from_data(CSS)
    Gtk.StyleContext.add_provider_for_screen(Gdk.Screen.get_default(), css,
                                             Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
    app = PairWindow(store)
    app.show_all()
    app.refresh()
    try:
        Gtk.main()
    finally:
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
