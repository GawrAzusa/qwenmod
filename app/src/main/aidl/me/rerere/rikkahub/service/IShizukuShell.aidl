package me.rerere.rikkahub.service;

// MOD r18.9: shell-uid Shizuku UserService for the shizuku_shell tool.
// Replaces the hanging Shizuku.newProcess reflection path (echo/id/ping got zero output
// and timed_out=true); executes `sh -c` inside the bound shell-uid process and returns JSON.
interface IShizukuShell {
    String execShell(String command, int timeoutMs, int maxOutputChars);
}