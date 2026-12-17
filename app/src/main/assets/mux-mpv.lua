-- mux-mpv-version: 3
--
-- Mux-mpv hook for Termux mpv.
--
-- When mpv opens a file that has a real video track (not cover art, not a
-- still image) this script hands the picture to the Mux-mpv Android app:
--   1. it makes sure mpv has a JSON IPC socket,
--   2. it bridges that socket to the app over 127.0.0.1 with socat,
--   3. it starts the app with `am start`.
-- mpv keeps playing the audio in Termux and stays the master clock; the app
-- shows the video in step with it and sends its controls back to mpv.
-- Audio-only files never start the app.
--
-- Closing the app pauses mpv; resuming mpv in Termux reopens the app at that
-- point, so sound and picture always stay together.
--
-- Options, in ~/.config/mpv/script-opts/mux-mpv.conf:
--   enabled=yes           set to no to keep mpv in the terminal
--   skip_if_display=yes   do nothing when DISPLAY/WAYLAND_DISPLAY is set (Termux:X11)
--   connect_timeout=15    seconds the app gets to connect
--   pause_on_close=yes    no: closing the app leaves mpv playing the sound only
--
-- To reopen the app for the current video after closing it, bind a key in
-- ~/.config/mpv/input.conf:   V script-binding mux-mpv/open

local mp = require "mp"
local msg = require "mp.msg"
local options = require "mp.options"

local APP = "com.mhrahmankwoshik.muxmpv/.PlayerActivity"

local opts = {
    enabled = true,
    skip_if_display = true,
    connect_timeout = 15,
    pause_on_close = true,
}
options.read_options(opts, "mux-mpv")

local prefix = os.getenv("PREFIX") or ""
if not prefix:find("com.termux", 1, true) then
    msg.verbose("not running inside Termux, staying idle")
    return
end

local session = nil    -- the open bridge to the app, if any
local saved_vid = nil  -- the vid value replaced with "no" while the app shows video
local reopen_on_resume = false -- the app was closed; bring it back when mpv plays again
local open_app             -- defined below

local function random_hex(n)
    local f = io.open("/dev/urandom", "rb")
    local bytes = f and f:read(n)
    if f then f:close() end
    if not bytes or #bytes < n then
        math.randomseed(os.time() + mp.get_property_number("pid", 0))
        local t = {}
        for i = 1, n do t[i] = string.char(math.random(0, 255)) end
        bytes = table.concat(t)
    end
    return (bytes:gsub(".", function(c) return string.format("%02x", c:byte()) end))
end

local function has_video()
    for _, t in ipairs(mp.get_property_native("track-list") or {}) do
        if t.type == "video" and not t.albumart and not t.image then
            return true
        end
    end
    return false
end

local function ipc_socket()
    local path = mp.get_property("input-ipc-server", "")
    if path == "" then
        path = string.format("%s/tmp/mux-mpv-%d.sock", prefix, mp.get_property_number("pid", 0))
        os.remove(path) -- stale socket from an earlier mpv with the same pid
        mp.set_property("input-ipc-server", path)
        -- mpv leaves the socket file behind; ours is removed when mpv exits.
        mp.register_event("shutdown", function() os.remove(path) end)
        return path
    end
    return mp.command_native({ "expand-path", path })
end

local function restore_video()
    if saved_vid ~= nil then
        mp.set_property("vid", saved_vid)
        saved_vid = nil
    end
end

local function bridge_closed(s, result, err)
    if session ~= s then return end
    session = nil
    if s.attached then
        msg.info("Mux-mpv closed")
        -- Resumed in the moment between the app's goodbye and the socket closing.
        if reopen_on_resume and not mp.get_property_bool("pause", true) then
            reopen_on_resume = false
            if has_video() then open_app() end
        end
        return
    end
    local why = err or "the app did not connect"
    if result then
        if result.error_string == "init" then
            why = "socat is not installed (pkg install socat)"
        elseif result.stderr and result.stderr ~= "" then
            why = result.stderr:gsub("%s+$", "")
        end
    end
    msg.error("Mux-mpv: " .. why)
    mp.osd_message("Mux-mpv: " .. why, 4)
    restore_video()
    if s.resume then mp.set_property_bool("pause", false) end
end

-- termux-am asks the running Termux app over a socket (~50 ms); plain am boots a
-- Java VM first (over a second). Use termux-am when present, am if it fails.
local termux_am = prefix .. "/bin/termux-am"
local function file_exists(path)
    local f = io.open(path, "r")
    if f then f:close() end
    return f ~= nil
end

local function start_activity(am_args, use_am)
    local tool = (not use_am and file_exists(termux_am)) and termux_am or "am"
    local args = { tool }
    for _, a in ipairs(am_args) do args[#args + 1] = a end
    mp.command_native_async({
        name = "subprocess",
        playback_only = false,
        capture_stdout = true,
        capture_stderr = true,
        args = args,
    }, function(success, result, err)
        local out = result and ((result.stdout or "") .. (result.stderr or "")) or (err or "")
        if success and result and result.status == 0 and not out:find("Error", 1, true) then return end
        if tool ~= "am" then
            msg.verbose("termux-am failed (" .. out .. "), trying am")
            start_activity(am_args, true)
        else
            msg.error("could not start Mux-mpv: " .. out)
        end
    end)
end

function open_app()
    reopen_on_resume = false
    if session then
        mp.osd_message("Mux-mpv is already open", 2)
        return
    end
    local sock = ipc_socket()
    local token = random_hex(16)
    local s = {
        port = 20000 + tonumber(token:sub(1, 4), 16) % 40000,
        token = token,
        resume = not mp.get_property_bool("pause", false),
        attached = false,
    }
    session = s

    -- The app reads this back over the socket to prove it reached this mpv.
    mp.set_property("user-data/mux-mpv/token", token)
    -- Hold playback until the app shows the first frame; the app resumes it.
    mp.set_property_bool("pause", true)
    -- Termux has no video output of its own; let the app draw instead.
    if saved_vid == nil then saved_vid = mp.get_property("vid", "auto") end
    mp.set_property("vid", "no")

    local tries = math.max(1, math.floor(opts.connect_timeout * 4))
    mp.command_native_async({
        name = "subprocess",
        playback_only = false,
        capture_stderr = true,
        args = {
            "socat",
            "UNIX-CONNECT:" .. sock .. ",retry=20,interval=0.1",
            string.format("TCP:127.0.0.1:%d,retry=%d,interval=0.25", s.port, tries),
        },
    }, function(_, result, err) bridge_closed(s, result, err) end)

    start_activity({
        "start", "-n", APP,
        "--ei", "port", tostring(s.port),
        "--es", "token", token,
        "--ez", "resume", tostring(s.resume),
    })
    msg.info("handing the video to Mux-mpv")
end

mp.register_script_message("mux-mpv-attached", function()
    if session then session.attached = true end
end)

-- Sent by the app when the user closes it ("held": the app had mpv paused,
-- waiting for its picture).
mp.register_script_message("mux-mpv-detached", function(held)
    if opts.pause_on_close then
        mp.set_property_bool("pause", true)
        reopen_on_resume = true
        msg.info("Mux-mpv closed: paused. Resume to bring the video back.")
        mp.osd_message("Mux-mpv: paused. Resume to bring the video back.", 3)
    elseif held == "held" then
        mp.set_property_bool("pause", false)
    end
end)

mp.observe_property("pause", "bool", function(_, paused)
    if paused == false and reopen_on_resume and session == nil then
        reopen_on_resume = false
        if has_video() then
            mp.osd_message("Mux-mpv: opening the video…", 3)
            open_app()
        end
    end
end)

mp.add_hook("on_preloaded", 50, function()
    reopen_on_resume = false
    -- While the app is attached it follows playlist changes itself.
    if session then return end
    restore_video()
    if not opts.enabled then return end
    if opts.skip_if_display and (os.getenv("DISPLAY") or os.getenv("WAYLAND_DISPLAY")) then return end
    -- Termux's own mpv.conf sets vid=no (it has no video output), so only an
    -- explicit --no-video on the command line means "keep the video off".
    if mp.get_property("vid") == "no"
        and mp.get_property_bool("option-info/vid/set-from-commandline", false) then
        return
    end
    if has_video() then open_app() end
end)

mp.add_key_binding(nil, "open", function()
    if has_video() then
        open_app()
    else
        mp.osd_message("Mux-mpv: this file has no video", 2)
    end
end)
