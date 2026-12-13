"""Prompt for remote PostgreSQL/Redis credentials and store them in ignored .env."""
from __future__ import annotations

import os
import pathlib
import re
import shlex
import tkinter as tk
from tkinter import messagebox

ROOT = pathlib.Path(__file__).resolve().parents[2]
ENV_FILE = ROOT / ".env"


def main() -> None:
    root = tk.Tk()
    root.title("Configure remote database services")
    root.resizable(False, False)
    root.attributes("-topmost", True)

    frame = tk.Frame(root, padx=18, pady=16)
    frame.pack(fill="both", expand=True)
    tk.Label(frame, text="PostgreSQL password (qwenpaw-sbs-creator)").grid(
        row=0, column=0, sticky="w", pady=(0, 4)
    )
    db_entry = tk.Entry(frame, show="*", width=48)
    db_entry.grid(row=1, column=0, sticky="ew", pady=(0, 12))
    tk.Label(frame, text="Redis password (qwenpaw-sbs-creator)").grid(
        row=2, column=0, sticky="w", pady=(0, 4)
    )
    redis_entry = tk.Entry(frame, show="*", width=48)
    redis_entry.grid(row=3, column=0, sticky="ew", pady=(0, 16))
    error = tk.StringVar()
    tk.Label(frame, textvariable=error, fg="firebrick").grid(row=4, column=0, sticky="w")

    def save() -> None:
        db_password = db_entry.get()
        redis_password = redis_entry.get()
        if not db_password or not redis_password:
            error.set("Both passwords are required.")
            return
        if any(c in db_password + redis_password for c in "\r\n\0"):
            error.set("Passwords cannot contain newline characters.")
            return

        values = {
            "DB_URL": "jdbc:postgresql://qwenpaw-sbs-creator:5432/stock?stringtype=unspecified",
            "DB_USER": "postgres",
            "DB_PASSWORD": db_password,
            "REDIS_HOST": "qwenpaw-sbs-creator",
            "REDIS_PORT": "6379",
            "REDIS_PASSWORD": redis_password,
        }
        original = ENV_FILE.read_text(encoding="utf-8-sig") if ENV_FILE.exists() else ""
        lines: list[str] = []
        seen: set[str] = set()
        pattern = re.compile(r"^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=.*$")
        for line in original.splitlines():
            match = pattern.match(line)
            key = match.group(1) if match else None
            if key in values:
                if key not in seen:
                    lines.append(f"{key}={shlex.quote(values[key])}")
                    seen.add(key)
            else:
                lines.append(line)
        for key, value in values.items():
            if key not in seen:
                lines.append(f"{key}={shlex.quote(value)}")
        ENV_FILE.write_text("\n".join(lines).rstrip() + "\n", encoding="utf-8")
        if os.name != "nt":
            ENV_FILE.chmod(0o600)
        db_entry.delete(0, tk.END)
        redis_entry.delete(0, tk.END)
        messagebox.showinfo("Saved", "Credentials saved to the ignored .env file.", parent=root)
        root.destroy()

    buttons = tk.Frame(frame)
    buttons.grid(row=5, column=0, sticky="e")
    tk.Button(buttons, text="Cancel", command=root.destroy).pack(side="right", padx=(8, 0))
    tk.Button(buttons, text="Save", command=save, default="active").pack(side="right")
    db_entry.focus_set()
    root.bind("<Return>", lambda _event: save())
    root.mainloop()


if __name__ == "__main__":
    main()
