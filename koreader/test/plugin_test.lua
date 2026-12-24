-- Tests the OPDShelf KOReader plugin against stand-ins for the KOReader modules it uses.
-- Run from the repository root: luajit koreader/test/plugin_test.lua koreader/opdshelf.koplugin
-- (needs luajit and lua-cjson).
package.cpath = package.cpath .. ";/usr/lib/x86_64-linux-gnu/lua/5.1/?.so"
local cjson = require("cjson")
local plugin_dir = arg[1]
package.path = plugin_dir .. "/?.lua;" .. package.path

local log = {}
local function note(...) local t = {} for i = 1, select("#", ...) do t[#t+1] = tostring(select(i, ...)) end log[#log+1] = table.concat(t, " ") print("  >", log[#log]) end

local scheduled = {}
local http_responses = {}
local requests = {}
local online = true
local shown = {}

local function settingsStore()
    local data = {}
    return {
        readSetting = function(self, k, default) if data[k] == nil and default ~= nil then data[k] = default end return data[k] end,
        saveSetting = function(self, k, v) data[k] = v end,
        delSetting = function(self, k) data[k] = nil end,
        flush = function() end,
        data = data,
    }
end
local global_settings = settingsStore()
global_settings:saveSetting("device_id", "KOBO-ID")
_G.G_reader_settings = global_settings

local Widget = {}
function Widget:extend(o) o = o or {} setmetatable(o, self) self.__index = self return o end
function Widget:new(o) o = o or {} setmetatable(o, self) self.__index = self if o.init then o:init() end return o end

local function dialog(kind) return function() return { new = function(_, o) o.kind = kind return o end } end end
package.preload["ui/widget/container/widgetcontainer"] = function() return Widget end
package.preload["ui/widget/confirmbox"] = dialog("confirm")
package.preload["ui/widget/multiconfirmbox"] = dialog("choose")
package.preload["ui/widget/infomessage"] = dialog("info")
package.preload["ui/widget/buttondialog"] = dialog("buttons")
package.preload["ui/widget/inputdialog"] = dialog("input")
package.preload["ui/widget/multiinputdialog"] = dialog("form")
package.preload["ui/widget/notification"] = function() return {
    SOURCE_ALWAYS_SHOW = 1,
    notify = function(_, text) shown[#shown+1] = { kind = "notification", text = text } note("notify", text) end,
} end
package.preload["dispatcher"] = function() return { registerAction = function() end } end
package.preload["datastorage"] = function() return { getSettingsDir = function() return "/settings" end, getDataDir = function() return "/data" end } end
package.preload["device"] = function() return { model = "Kobo_test" } end
package.preload["ui/event"] = function() return { new = function(_, name, ...) return { name = name, args = { ... } } end } end
package.preload["json"] = function() return { encode = cjson.encode, decode = cjson.decode } end
local files = {}
package.preload["luasettings"] = function() return { open = function(_, path) files[path] = files[path] or settingsStore() return files[path] end } end
package.preload["ui/network/manager"] = function() return {
    isOnline = function() return online end,
    runWhenOnline = function(_, f) f() end,
} end
package.preload["ui/uimanager"] = function() return {
    show = function(_, w) shown[#shown+1] = w note("show", w.kind, w.text) end,
    close = function(_, w) note("close", w.kind) end,
    scheduleIn = function(_, s, f) scheduled[#scheduled+1] = { s = s, f = f } end,
    nextTick = function(_, f) f() end,
    unschedule = function(_, f) for i = #scheduled, 1, -1 do if scheduled[i].f == f then table.remove(scheduled, i) end end end,
    setDirty = function() end,
    forceRePaint = function() note("repaint") end,
} end
-- Runs what is scheduled (once)
local function runScheduled()
    local list = scheduled
    scheduled = {}
    for _, item in ipairs(list) do item.f() end
end
local function respond(code, body) http_responses[#http_responses+1] = { code, type(body) == "table" and cjson.encode(body) or body } end
package.preload["socket.http"] = function() return { request = function(req)
    local body = req.source and req.source() or nil
    requests[#requests+1] = { method = req.method, url = req.url, headers = req.headers, body = body and cjson.decode(body) }
    note("http", req.method, req.url, body or "")
    local r = table.remove(http_responses, 1) or { 200, "{}" }
    if r[1] == "offline" then return nil, "connection refused" end
    req.sink(r[2]) req.sink(nil)
    return 1, r[1], {}, "HTTP/1.1"
end } end
package.preload["logger"] = function() return { warn = function(...) note("warn", ...) end, dbg = function() end } end
package.preload["ltn12"] = function() return {
    source = { string = function(s) local done = false return function() if done then return nil end done = true return s end end },
    sink = {
        table = function(t) return function(chunk) if chunk then t[#t+1] = chunk end return 1 end end,
        file = function(f) return function(chunk) if chunk then f:write(chunk) else f:close() end return 1 end end,
    },
} end
package.preload["mime"] = function() return { b64 = function(s) return "B64(" .. s .. ")" end } end
-- The live connection never connects in these tests
package.preload["socket"] = function() return { tcp = function() return {
    settimeout = function() end, connect = function() return nil, "timeout" end, close = function() end,
} end } end
package.preload["socketutil"] = function() return { set_timeout = function() end, reset_timeout = function() end } end
package.preload["util"] = function() return {
    cleanupSelectedText = function(s) return (s:gsub("^%s+", ""):gsub("%s+$", "")) end,
    trim = function(s) return (s:gsub("^%s+", ""):gsub("%s+$", "")) end,
} end
package.preload["ffi/util"] = function() return { template = function(s, ...)
    local args = { ... }
    return (s:gsub("%%(%d)", function(i) return tostring(args[tonumber(i)]) end))
end } end
package.preload["gettext"] = function() return function(s) return s end end

-- A book of words: xpointers are "/body/DocFragment[1]/body/p[1]/text().N" with N a word index
local words = {}
for i = 1, 400 do words[i] = "w" .. i end
local function xp(n) return "/body/DocFragment[1]/body/p[1]/text()." .. n end
local function idx(x) return tonumber(x:match("%.(%d+)$")) end
local page_first, page_size = 1, 20
local selection_drawn
local doc = {
    info = { has_pages = false, doc_height = 1000 },
    file = "/books/book.epub",
    getPrevVisibleWordStart = function(_, x) local n = idx(x) return n > 1 and xp(n - 1) or nil end,
    getNextVisibleWordEnd = function(_, x) local n = idx(x) return n < #words and xp(n + 1) or nil end,
    getTextFromXPointers = function(_, a, b, draw) if draw then selection_drawn = { a, b } end local t = {} for i = idx(a), idx(b) - 1 do t[#t+1] = words[i] end return table.concat(t, " ") end,
    getPosFromXPointer = function(_, x) return idx(x) * 5 end,
    isXPointerInDocument = function(_, x) return idx(x) ~= nil and idx(x) <= #words end,
    findAllText = function(_, pattern)
        local hits = {}
        for i = 1, #words do
            local t = {}
            for j = i, math.min(#words, i + 5) do t[#t+1] = words[j] end
            if table.concat(t, " "):sub(1, #pattern) == pattern then hits[#hits+1] = { start = xp(i), ["end"] = xp(i + 1) } end
        end
        return hits
    end,
    isXPointerInCurrentPage = function(_, x) local n = idx(x) return n >= page_first and n < page_first + page_size end,
    clearSelection = function() selection_drawn = nil note("clearSelection") end,
}
local doc_settings = settingsStore()
doc_settings:saveSetting("partial_md5_checksum", "DOCHASH")
local highlight_buttons = {}
local dict_buttons = {}
local went_back_from
local events = {}
local ui
ui = {
    document = doc, doc_settings = doc_settings,
    rolling = {
        getLastProgress = function() return xp(page_first) end,
        getLastPercent = function() return page_first / #words end,
    },
    highlight = { addToHighlightDialog = function(_, id, fn) highlight_buttons[id] = fn end },
    dictionary = { addToDictButtons = function(_, spec) dict_buttons[spec.id] = spec end },
    link = { addCurrentLocationToStack = function() went_back_from = page_first end },
    annotation = { annotations = {}, addItem = function(self, item)
        item.datetime = "1999-01-01 00:00:00" -- KOReader stamps new items with now
        table.insert(self.annotations, item)
        return #self.annotations
    end },
    handleEvent = function(_, e)
        events[#events+1] = e
        note("event", e.name, e.args[1])
        if e.name == "GotoXPointer" then
            page_first = idx(e.args[1])
            -- KOReader tells plugins the page changed
            for _, plugin in ipairs(ui.plugins or {}) do plugin:onPageUpdate() end
        end
    end,
}

-- Progress sync pointed to OPDShelf before
files["/settings/kosync.lua"] = settingsStore()
files["/settings/kosync.lua"]:saveSetting("settings", { custom_server = "https://books.example/kosync/", username = "admin", userkey = "KEY" })

local OPDShelf = dofile(plugin_dir .. "/main.lua")
local state = function() return files["/settings/opdshelf.lua"] end
local function check(cond, msg) if not cond then error("FAILED: " .. msg, 2) end print("ok - " .. msg) end
local function last() return requests[#requests] end
local function open()
    local p = OPDShelf:new{ ui = ui, dialog = {}, view = {} }
    ui.plugins = { p }
    p:onReaderReady()
    return p
end
local function remote(device, n, age, extra)
    local r = { progress = xp(n), percentage = n / #words, device = device, device_id = device, timestamp = os.time() - (age or 0) }
    for k, v in pairs(extra or {}) do r[k] = v end
    return r
end

-- 1. Account
local p = OPDShelf:new{ ui = ui, dialog = {}, view = {} }
check(state():readSetting("server") == "https://books.example", "takes the server from Progress sync, without /kosync")
check(state():readSetting("username") == "admin", "and its username")
check(not p:ready(), "but needs the password")
state():saveSetting("password", "secret")
state():saveSetting("live", false)
-- Highlights are tested on their own, further down
state():saveSetting("sync_notes", false)
p:makeClient()
check(p:ready(), "ready with a password")

-- 2. Set as last position
p = open()
check(#scheduled == 1, "syncs once the book is open")
respond(200, { current = remote("WEB", 1, 5000) }) -- nothing newer: stays
runScheduled()
check(last().method == "GET" and last().url == "https://books.example/api/progress/DOCHASH", "asks the server where the book is")
check(last().headers.Authorization == "Basic B64(admin:secret)", "with the server's own login")
local hl = { ui = ui, selected_text = { pos0 = xp(12), pos1 = xp(14), text = " w12 w13 " }, onClose = function() end }
local button = highlight_buttons["00_opdshelf_last_position"](hl)
check(button.show_in_highlight_dialog_func() == true, "selection button for reflowable books")
respond(200, { accepted = true, current = remote("KOBO-ID", 12), server_time = os.time() })
button.callback()
check(log[#log - 1]:match("^http PUT") and log[#log - 2] == "repaint", "the mark is painted before sending it")
local put = last().body
check(last().method == "PUT" and last().url == "https://books.example/api/progress/DOCHASH", "PUTs to OPDShelf's own API")
check(put.manual == true and put.progress == xp(12) and put.device_id == "KOBO-ID" and put.device == "Kobo_test", "sends the selection start as a manual position")
check(put.context.selected == "w12 w13" and put.context.before:match("w11$") and put.context.after:match("^w12"), "with the text around it")
check(put.timestamp and put.sent_at and put.percentage == 0.06, "and the time it was read and sent")
check(shown[#shown].text:match("Last position set") and shown[#shown].kind == "notification", "confirms it without covering the page")
check(p.point == xp(12) and doc_settings:readSetting("opdshelf_point") == xp(12), "keeps the point to draw it on the page")

-- 3. Turning pages sends the position a few seconds later
page_first = 21; p:onPageUpdate()
check(doc_settings:readSetting("opdshelf_mark") == nil, "leaving the marked page forgets the mark")
check(p.point == xp(12), "but the point stays drawn until another one replaces it")
check(#scheduled == 1 and scheduled[1].s == 3, "schedules sending the position")
page_first = 41; p:onPageUpdate()
check(#scheduled == 1, "only once while turning pages")
respond(200, { accepted = true, current = remote("KOBO-ID", 41) })
runScheduled()
check(last().body.progress == xp(41) and not last().body.manual, "sends the new page")
check(last().body.context.after:match("^w41 w42") and last().body.context.before:match("w40$"), "with the text there, so other readers can check it")
check(not doc_settings:readSetting("opdshelf_sync").moved, "and the server agrees")

-- 4. Offline: kept, sent when back online
online = false
page_first = 61; p:onPageUpdate()
local n = #requests
runScheduled()
check(#requests == n, "nothing sent while offline")
check(state():readSetting("pending").DOCHASH.progress == xp(61), "kept in the queue")
online = true
respond(200, { accepted = true, current = remote("KOBO-ID", 61) })
respond(200, { current = remote("KOBO-ID", 61) })
p:onNetworkConnected(); runScheduled()
check(requests[n + 1].method == "PUT" and requests[n + 1].body.progress == xp(61), "sent once online")
check(next(state():readSetting("pending")) == nil, "and removed from the queue")
p:onCloseDocument()

-- 5. Opening the book when another device went further: goes there
page_first = 61
p = open()
respond(200, { current = remote("Pixel", 100) })
runScheduled()
check(events[#events].name == "GotoXPointer" and events[#events].args[1] == xp(100), "goes to where the other device is")
check(shown[#shown].kind == "notification" and shown[#shown].text:match("Pixel"), "and says from which device")
check(#scheduled == 0, "moving there is not sent back as reading")
p:onCloseDocument()

-- 5b. The xpointer leads to other words than the ones saved with it (another
-- reader built the chapter otherwise): goes where those words are
page_first = 100
p = open()
respond(200, { current = remote("Pixel", 300, 0, { context = { before = "w148 w149", after = "w150 w151 w152 w153" } }) })
runScheduled()
check(events[#events].name == "GotoXPointer" and events[#events].args[1] == xp(150), "finds the saved text when the xpointer leads elsewhere")
p:onCloseDocument()
page_first = 100
p = open()
respond(200, { current = remote("Pixel", 200, 0, { context = { after = "w200 w201 w202" } }) })
runScheduled()
check(events[#events].args[1] == xp(200), "and keeps the xpointer when its text matches")
p:onCloseDocument()
page_first = 100

-- 6. Another device behind: asks
p = open()
respond(200, { current = remote("Web", 80) })
runScheduled()
check(shown[#shown].kind == "confirm" and shown[#shown].text:match("Behind on Web"), "asks before going back")
respond(200, { accepted = true, current = remote("KOBO-ID", 100) })
shown[#shown].cancel_callback()
check(last().method == "PUT" and last().body.progress == xp(100), "staying makes this device's position the latest")
p:onCloseDocument()

-- 7. Read here offline, and further on another device meanwhile: lets you choose
p = open()
respond(200, { current = remote("KOBO-ID", 100) })
runScheduled()
online = false
page_first = 121; p:onPageUpdate(); runScheduled()
p:onCloseDocument()
online = true
p = open()
-- The queued page is sent, but the phone read later
respond(200, { accepted = false, current = remote("Phone", 150) })
runScheduled()
check(shown[#shown].kind == "choose" and shown[#shown].text:match("Phone"), "both read since they last synced: asks where to continue")
local n2 = #requests
shown[#shown].choice2_callback()
check(events[#events].args[1] == xp(150), "choosing the other device goes there")
check(#requests == n2, "without sending anything")
-- The same choice the other way round
online = false
page_first = 170; p:onPageUpdate(); runScheduled()
online = true
respond(200, { accepted = false, current = remote("Phone", 180, 0) })
p:flush()
check(shown[#shown].kind == "choose", "asks again for a new conflict")
respond(200, { accepted = true, current = remote("KOBO-ID", 170) })
shown[#shown].choice1_callback()
check(last().method == "PUT" and last().body.progress == xp(170) and last().body.timestamp >= os.time() - 1, "choosing here sends it as read now, so it wins")

-- 8. Live updates while the book is open
local before = #shown
p:onStreamEvent("progress", cjson.encode({ document = "DOCHASH", current = remote("KOBO-ID", 170) }))
check(#shown == before, "its own position coming back is ignored")
p:onStreamEvent("progress", cjson.encode({ document = "OTHER", current = remote("Phone", 190) }))
check(#shown == before, "other books are ignored")
p.last_move = os.time()
p:onStreamEvent("progress", cjson.encode({ document = "DOCHASH", current = remote("Phone", 190) }))
check(shown[#shown].kind == "confirm" and shown[#shown].text:match("Further ahead on Phone"), "while reading, never moves the page: asks")
shown[#shown].ok_callback()
check(events[#events].args[1] == xp(190), "and goes there on Go")
p.last_move = os.time() - 600
p:onStreamEvent("progress", cjson.encode({ document = "DOCHASH", current = remote("Phone", 230) }))
check(events[#events].args[1] == xp(230), "when the device is just lying open, follows the other one by itself")
respond(200, { current = remote("Phone", 260) })
p:onStreamEvent("resync", "{}")
check(events[#events].args[1] == xp(260), "after missing events it asks the server again")

-- 9. A point set by hand on another device
p.last_move = os.time() - 600
page_first = 1
p:onStreamEvent("progress", cjson.encode({ document = "DOCHASH",
    current = remote("Firefox", 50, 0, { manual = true, context = { selected = "w50 w51 w52" } }) }))
check(shown[#shown].kind == "confirm" and shown[#shown].text:match("A point to continue this book from was set on Firefox"), "offers to go to a point set on another device")
shown[#shown].ok_callback()
check(events[#events].name == "GotoXPointer" and events[#events].args[1] == xp(50), "goes there")
check(p.point == xp(50), "a point set on another device replaces the one drawn")
check(selection_drawn and selection_drawn[1] == xp(50) and selection_drawn[2] == xp(53), "and highlights the marked words")
check(p:position() == xp(50), "the point is the position while it is on screen")
runScheduled()
check(selection_drawn == nil, "the highlight goes away")
p:onCloseDocument()

-- 10. Live connection: only while live sync is on and the book is open
state():saveSetting("live", true)
p = open()
respond(200, { current = remote("KOBO-ID", 50) })
runScheduled()
check(p.stream ~= nil and p.stream.url:match("^https://books.example/api/progress/events%?documents=DOCHASH&device_id=KOBO%-ID&device=.+") ~= nil, "opens the live connection for this book, saying which device listens")
check(p.stream.headers.Authorization == "Basic B64(admin:secret)", "with the login")
p:onSuspend()
check(p.stream == nil, "closes it when the device sleeps")
p:onCloseDocument()

-- 10b. Opening a book is not reading
state():saveSetting("live", false)
page_first = 100
p = open()
respond(200, { current = remote("KOBO-ID", 100) })
runScheduled()
local sync_state = p:docState()
local three_days_ago = os.time() - 3 * 86400
sync_state.read_at, sync_state.moved = three_days_ago, false
-- KOReader says the page changed on opening, laying out and drawing dialogs
p:onPageUpdate(); p:onPosUpdate(); p:onPageUpdate()
check(#scheduled == 0 and not sync_state.moved and sync_state.read_at == three_days_ago and p.last_move == nil,
    "opening a book, or drawing its page again, is not reading")
-- Read here earlier while offline, and on a phone meanwhile
sync_state.moved = true
local n4 = #requests
p:handleRemote(remote("Phone", 90), "open")
check(shown[#shown].kind == "choose" and shown[#shown].text:find("Here: 25 %, 3 days ago", 1, true),
    "the conflict says when it was really read here, not \"just now\"")
p:onPageUpdate()
shown[#shown].cancel_callback()
check(#requests == n4 and #scheduled == 0 and sync_state.read_at == three_days_ago, "seeing it and cancelling sends nothing and changes no time")
page_first = 101; p:onPageUpdate()
check(#scheduled == 1 and p.last_move and sync_state.read_at >= os.time() - 1, "turning a page is reading")
p:onCloseDocument()
scheduled = {}


-- 11. Highlights and notes
state():saveSetting("live", false)
state():saveSetting("sync_notes", nil)
local annotations = ui.annotation.annotations
p = open()
respond(200, { current = remote("KOBO-ID", 50) })
local web_note = { id = "web1", text = "w30 w31 w32", note = "From the browser", color = "green", style = "lighten",
    pos0 = xp(30), pos1 = xp(33), chapter = "One", percentage = 0.075, created = os.time() - 100, updated = os.time() - 50,
    cfi = "epubcfi(/6/2!/4/2,/1:0,/1:9)", device = "Firefox", device_id = "web" }
respond(200, { annotations = { web_note, { id = "gone", deleted = true, updated = os.time() } } })
runScheduled()
check(last().method == "GET" and last().url == "https://books.example/api/annotations/DOCHASH", "gets the book's highlights after opening it")
check(#annotations == 1 and annotations[1].opdshelf_id == "web1" and annotations[1].note == "From the browser"
    and annotations[1].color == "green" and annotations[1].pos0 == xp(30), "adds the highlight made in the browser")
check(annotations[1].datetime ~= "1999-01-01 00:00:00", "keeping when it was made")
check(events[#events].name == "AnnotationsModified", "and tells KOReader")
local n3 = #requests
p:onAnnotationsModified()
runScheduled()
check(#requests == n3, "a highlight that came from the server is not sent back")

-- Highlighted here
annotations[2] = { datetime = os.date("%Y-%m-%d %H:%M:%S"), text = "w50 w51", pos0 = xp(50), pos1 = xp(52),
    color = "red", drawer = "underscore", chapter = "Two", page = xp(50) }
p:onAnnotationsModified()
check(scheduled[#scheduled].s == 2, "sends new highlights a moment later")
respond(200, { annotations = { web_note, { id = "placeholder" } } })
runScheduled()
local sent = last().body
check(last().method == "PUT" and last().url == "https://books.example/api/annotations/DOCHASH", "PUTs them")
check(#sent.annotations == 1 and sent.annotations[1].id:match("^kKOBOID") and sent.annotations[1].color == "red"
    and sent.annotations[1].style == "underscore" and sent.annotations[1].pos0 == xp(50) and sent.annotations[1].percentage == 0.25,
    "with an id of their own, colour, style, place and how far in the book")
check(sent.device_id == "KOBO-ID" and sent.sent_at, "saying which device sends them, and when")
local mine = sent.annotations[1]
mine.updated = os.time()

-- A note added to the browser's highlight
annotations[1].note = "Added on the Kobo"
p:onAnnotationsModified()
mine.created = mine.created or os.time()
respond(200, { annotations = { web_note, mine } })
runScheduled()
local function sentById(id) for _, a in ipairs(last().body.annotations) do if a.id == id then return a end end end
check(sentById("web1") and sentById("web1").note == "Added on the Kobo", "sends a changed note")
check(sentById("web1").cfi == web_note.cfi, "keeping what the web reader needs to find it")
check(sentById(mine.id), "and again what the server did not confirm")

-- Deleted here, while offline
online = false
table.remove(annotations, 1)
p:onAnnotationsModified()
runScheduled()
online = true
respond(200, { current = remote("KOBO-ID", 50) })
respond(200, { annotations = { web_note, mine } })
respond(200, { annotations = { mine } })
p:onNetworkConnected(); runScheduled()
local put = last().body.annotations
check(last().method == "PUT" and #put == 1 and put[1].id == "web1" and put[1].deleted == true,
    "a deletion made offline goes out once online, and the server's copy does not bring it back")
check(#annotations == 1, "so it stays deleted here")

-- Live: changed and deleted on another device
p:onStreamEvent("annotations", cjson.encode({ document = "DOCHASH", annotations = {
    { id = mine.id, text = mine.text, pos0 = mine.pos0, pos1 = mine.pos1, color = "blue", style = "lighten",
      note = "Edited on the phone", updated = os.time() + 10, device_id = "phone" } } }))
check(annotations[1].color == "blue" and annotations[1].note == "Edited on the phone" and annotations[1].drawer == "lighten",
    "a change made on another device arrives live")
local new_one = { id = "phone2", text = "w70 w71", pos0 = xp(70), pos1 = xp(72), color = "yellow", updated = os.time(), device_id = "phone" }
p:onStreamEvent("annotations", cjson.encode({ document = "DOCHASH", annotations = { new_one } }))
check(#annotations == 2 and shown[#shown].text:match("A highlight arrived"), "and so does a new one, with a note on screen")
local lost = { id = "lost", text = "not in this book", pos0 = "/body/DocFragment[9]/p", pos1 = "/body/DocFragment[9]/p[2]", updated = os.time() }
p:onStreamEvent("annotations", cjson.encode({ document = "DOCHASH", annotations = { lost } }))
check(#annotations == 2, "a highlight whose text is not in this copy is left out")
p:onStreamEvent("annotations", cjson.encode({ document = "DOCHASH", annotations = { { id = "phone2", deleted = true, updated = os.time() + 20 } } }))
check(#annotations == 1 and annotations[1].opdshelf_id == mine.id, "a deletion made elsewhere removes it here")
n3 = #requests
p:onAnnotationsModified(); runScheduled()
check(#requests == n3, "nothing to send back after applying them")
p:onCloseDocument()

-- 12. The home screen as KOReader's start screen
local start_with = { sub_item_table = { { text = "file browser" } }, text_func = function() return "Start with: file browser" end }
local menu_items = { start_with = start_with }
p:addToMainMenu(menu_items)
p:addToMainMenu(menu_items)
check(#start_with.sub_item_table == 2 and start_with.sub_item_table[2].text == "OPDShelf home", "adds the home screen to Start with, once")
check(start_with.text_func() == "Start with: file browser", "keeps KOReader's text for its own choices")
start_with.sub_item_table[2].callback()
check(global_settings:readSetting("start_with") == "opdshelf" and start_with.sub_item_table[2].checked_func(), "can be chosen")
check(start_with.text_func() == "Start with: OPDShelf home", "and says so")
check(menu_items.opdshelf.sub_item_table_func()[1].text == "OPDShelf home", "the plugin's menu opens it")
start_with.sub_item_table[1].callback = function() global_settings:saveSetting("start_with", "filemanager") end
start_with.opdshelf = nil
p:addStartWith(menu_items)
start_with.sub_item_table[1].callback()
check(not p:launcherEnabled(), "choosing another start screen turns it off")
state():saveSetting("launcher", nil)
check(p:launcherEnabled(), "it is on by default")
global_settings:saveSetting("start_with", "last")
check(not p:launcherEnabled(), "unless KOReader starts with something else")
p:setLauncher(true)
check(p:launcherEnabled() and global_settings:readSetting("start_with") == "opdshelf", "and can be turned on")
-- The file browser's home button and Start with menu
local FakeFM = { onHome = function() return "home folder" end }
local FakeMenu = { getStartWithMenuTable = function() return { sub_item_table = { { text = "file browser", callback = function() end } } } end }
package.loaded["apps/filemanager/filemanager"] = FakeFM
package.loaded["apps/filemanager/filemanagermenu"] = FakeMenu
p:patchFileManager()
p:patchFileManager()
local home_shown = 0
local fm_plugin = { launcherEnabled = function() return true end, showHome = function() home_shown = home_shown + 1 end }
check(FakeFM.onHome({ opdshelf = fm_plugin }) == true and home_shown == 1, "the home button opens the home screen")
fm_plugin.launcherEnabled = function() return false end
check(FakeFM.onHome({ opdshelf = fm_plugin }) == "home folder", "or the home folder when it is off")
local menu = FakeMenu.getStartWithMenuTable()
check(#menu.sub_item_table == 2 and menu.sub_item_table[2].text == "OPDShelf home", "Start with lists it however its menu is built")
-- The home screen is up before the file browser is painted: at its Show event, not on a later tick
home_shown = 0
local launcher_plugin = setmetatable({ ui = { file_chooser = {} }, launcherEnabled = function() return true end, showHome = fm_plugin.showHome }, { __index = OPDShelf })
launcher_plugin:onShow()
check(home_shown == 1, "the home screen opens as the file browser is shown")
launcher_plugin.launcherEnabled = function() return false end
launcher_plugin:onShow()
check(home_shown == 1, "but not when it is off")
launcher_plugin.ui = { document = {}, file_chooser = {} }
launcher_plugin.launcherEnabled = function() return true end
launcher_plugin:onShow()
check(home_shown == 1, "nor over a book")
global_settings:saveSetting("language", "es")
local _es = dofile(plugin_dir .. "/opdshelf_i18n.lua")
check(_es("Home") == "Inicio" and _es("Not in the catalog") == "Not in the catalog", "speaks Spanish, and English for the rest")
global_settings:saveSetting("language", "en")
check(_es("Home") == "Home", "and English otherwise")
do
    local device = require("device")
    local launcher = setmetatable({ ui = { file_chooser = {} } }, { __index = OPDShelf })
    local function screen(name)
        return { new = function() return { show = function() home_shown = name end } end }
    end
    package.loaded.opdshelf_home = screen("standard")
    package.loaded.opdshelf_kindle = screen("kindle")
    device.isKindle = function() return true end
    launcher:showHome()
    check(home_shown == "kindle", "the Kindle uses the cover shelf")
    device.isKindle = function() return false end
    launcher.home = nil
    launcher:showHome()
    check(home_shown == "standard", "other devices keep their existing launcher")
    package.loaded.opdshelf_home, package.loaded.opdshelf_kindle = nil, nil
end
-- Setup from the panel, updates and status
local Update = dofile(plugin_dir .. "/opdshelf_update.lua")
local tmp = os.tmpname()
os.remove(tmp)
local dir = tmp .. "/plugins/opdshelf.koplugin"
os.execute("mkdir -p '" .. dir .. "'")
local function write(path, text) local f = assert(io.open(path, "w")) f:write(text) f:close() end
local function exists(path) local f = io.open(path) if f then f:close() return true end return false end
local function read(path) local f = io.open(path) if not f then return nil end local t = f:read("*a") f:close() return t end
write(dir .. "/_meta.lua", 'return {\n    name = "opdshelf",\n    version = 202601010000,\n}')
local setup = cjson.encode({ server = "http://new.example", username = "dani", password = "pw" })
write(dir .. "/opdshelf_setup.json", setup)
local q = OPDShelf:new{ ui = ui, dialog = {}, view = {}, path = dir }
check(state():readSetting("server") == "https://books.example", "an account already set up stays")
check(not exists(dir .. "/opdshelf_setup.json"), "and the setup file is removed, as it holds the password")
-- ... unless the server turned that account down: the plugin downloaded again with the new password is used
respond(401, { error = "Unauthorized" })
q.client:getProgress("0123456789abcdef0123456789abcdef")
check(state():readSetting("auth_rejected") == true, "a 401 is remembered")
write(dir .. "/opdshelf_setup.json", setup)
q = OPDShelf:new{ ui = ui, dialog = {}, view = {}, path = dir }
check(state():readSetting("server") == "http://new.example" and state():readSetting("password") == "pw"
    and not state():readSetting("auth_rejected"), "a setup replaces an account the server rejected")
state():saveSetting("server", "https://books.example")
state():saveSetting("password", "secret")
state():saveSetting("server", nil)
write(dir .. "/opdshelf_setup.json", setup)
q = OPDShelf:new{ ui = ui, dialog = {}, view = {}, path = dir }
check(state():readSetting("server") == "http://new.example" and state():readSetting("username") == "dani"
    and state():readSetting("password") == "pw" and q:ready(), "a plugin from the panel comes set up")
check(q:installedVersion() == 202601010000 and Update.describe(q:installedVersion()) == "2026-01-01 00:00", "knows its version")
-- KOReader's plugin loader copies the _meta.lua fields but name onto the plugin: none may hide a method
for _, key in ipairs({ "version", "fullname", "description" }) do
    check(OPDShelf[key] == nil, "no method is called like the _meta.lua field " .. key)
end

shown = {}
respond(200, { koreader = { version = 202601010000 } })
q:checkForUpdate(true)
check(last().url == "http://new.example/apps/versions.json" and shown[#shown].text == "OPDShelf is up to date.", "says when it is up to date")
respond(200, { koreader = { version = 202602020000 } })
q:checkForUpdate(false)
check(shown[#shown].kind == "confirm" and shown[#shown].text:find("2026-02-02 00:00", 1, true), "offers a newer version")
shown[#shown].cancel_callback()
local asked = #shown
respond(200, { koreader = { version = 202602020000 } })
q:checkForUpdate(false)
check(#shown == asked, "after Later, the next starts do not ask again")
respond(200, { koreader = { version = 202602020000 } })
q:checkForUpdate(true)
check(#shown == asked + 1 and shown[#shown].kind == "confirm", "but the menu still offers it")
state():saveSetting("update_snoozed_at", os.time() - 4 * 24 * 3600)
respond(200, { koreader = { version = 202602020000 } })
q:checkForUpdate(false)
check(#shown == asked + 2 and shown[#shown].kind == "confirm", "and a few days later it asks again")

local fs = {
    exists = exists,
    mkdir = function(path) os.execute("mkdir -p '" .. path .. "'") end,
    purge = function(path) os.execute("rm -rf '" .. path .. "'") end,
    unpack = function(zip, to)
        if read(zip) ~= "ZIP" then return false, "not a zip" end
        os.execute("mkdir -p '" .. to .. "/opdshelf.koplugin'")
        write(to .. "/opdshelf.koplugin/main.lua", "return {}")
        write(to .. "/opdshelf.koplugin/_meta.lua", "return { version = 202602020000 }")
        write(to .. "/opdshelf.koplugin/opdshelf_setup.json", "{}")
        return true
    end,
}
local fake = { download = function(_, url, path) write(path, url == Update.URL and "ZIP" or "") return true end }
check(Update.install(fake, dir, fs) == true and Update.localVersion(dir) == 202602020000, "installs the update in place")
check(not exists(dir .. "/opdshelf_setup.json") and not exists(dir .. ".old/main.lua")
    and not exists(tmp .. "/plugins/opdshelf-update.zip") and not exists(tmp .. "/plugins/opdshelf-update/main.lua"), "and leaves nothing behind")
local broken = { download = function(_, _url, path) write(path, "HTML") return true end }
local ok, why = Update.install(broken, dir, fs)
check(not ok and why == "not a zip" and Update.localVersion(dir) == 202602020000, "a bad download leaves the plugin as it was")

-- Unpacked with KOReader's ffi/archiver (Device:unpackArchive is gone from it)
local function archiver(entries, failure)
    local reader = {}
    local index = 0
    local function nextEntry()
        index = index + 1
        if not entries[index] then reader.err = failure end
        return entries[index]
    end
    function reader:open() return true end
    function reader:iterate() return nextEntry end
    function reader:extractToPath(key, destination)
        note("extract", key, destination)
        return true
    end
    function reader:close() self.err = nil end
    return { Reader = { new = function() return reader end } }
end
package.loaded["ffi/archiver"] = archiver({ { path = "opdshelf.koplugin/", mode = "directory" }, { path = "opdshelf.koplugin/main.lua", mode = "file" } })
log = {}
check(Update.unpack("/z.zip", "/to") == true and #log == 1 and log[1]:find("/to/opdshelf.koplugin/main.lua", 1, true), "unpacks the files with ffi/archiver")
package.loaded["ffi/archiver"] = archiver({ { path = "opdshelf.koplugin/main.lua", mode = "file" } }, "truncated")
ok, why = Update.unpack("/z.zip", "/to")
check(ok == false and why == "truncated", "a damaged zip is not taken as unpacked")
for _, path in ipairs({ "../main.lua", "opdshelf.koplugin/../../main.lua", "/main.lua", "folder\\main.lua" }) do
    package.loaded["ffi/archiver"] = archiver({ { path = path, mode = "file" } })
    log = {}
    check(Update.unpack("/z.zip", "/to") == false and #log == 0, "rejects invalid archive path " .. path)
end
package.loaded["ffi/archiver"] = nil
local device = require("device")
device.unpackArchive = function(_, archive, destination) return archive == "/z.zip" and destination == "/to" end
check(Update.unpack("/z.zip", "/to"), "older KOReader can still unpack updates")
device.unpackArchive = nil

-- The check nobody asks for waits for a connection, and is done once
local checks = 0
local auto = OPDShelf:new{ ui = { file_chooser = {}, menu = ui.menu }, path = dir }
local check_for_update = auto.checkForUpdate
auto.checkForUpdate = function(self, interactive)
    checks = checks + 1
    return check_for_update(self, interactive)
end
online = false
auto:autoCheckForUpdate()
check(checks == 0, "offline at start, no update check")
online = true
OPDShelf.instance = q
auto:autoCheckForUpdate()
check(checks == 0, "nor from a file browser that is gone")
OPDShelf.instance = auto
respond("offline", "")
auto:autoCheckForUpdate()
check(checks == 1, "an online device tries the update server")
respond(200, { koreader = { version = 202602020000 } })
auto:onNetworkConnected()
runScheduled()
auto:autoCheckForUpdate()
check(checks == 2, "retries after a connection failure and stops after a successful check")

shown = {}
state():saveSetting("pending", { A = {}, B = {} })
respond(401, "")
q:noteError("Something broke")
q:showStatus()
local status = shown[#shown].title
check(status:find("Version: 2026-02-02 00:00", 1, true) and status:find("Connection: wrong username or password", 1, true)
    and status:find("Positions waiting to be sent: 2", 1, true) and status:find("Last error: Something broke", 1, true), "the status screen says how things are")
state():saveSetting("pending", nil)
os.execute("rm -rf '" .. tmp .. "'")

-- The menu: where to go, this book, the settings in one submenu, the status
local menu = q:menuItems()
local labels = {}
for i, item in ipairs(menu) do labels[i] = item.text or item.text_func() end
check(table.concat(labels, "|") == "OPDShelf home|Library|Search the library|This book|Settings|Status and updates",
    "the menu has three groups and the status")
local book_actions = menu[4].sub_item_table
check(#book_actions == 4 and book_actions[1].text == "Sync this book now"
    and book_actions[3].text == "Go to the last position set", "what to do with the book open")
local settings = menu[5].sub_item_table_func()
local names = {}
for _i, item in ipairs(settings) do names[#names + 1] = item.text or item.text_func() end
names = table.concat(names, "|")
check(names:find("Server: ", 1, true) and names:find("Download folder: ", 1, true) and names:find("Show the home screen at start", 1, true)
    and names:find("Live sync while reading", 1, true), "and every setting in one place")
local heard
settings = q:settingsItems(function(what) heard = what end)
local chooser = q.chooseDownloadDir
q.chooseDownloadDir = function(_self, done) done() end
settings[3].callback()
q.chooseDownloadDir = chooser
check(heard == "folder", "the home screen hears when a setting it shows changed")

-- 14. Positions are only dropped when OPDShelf itself refuses them
doc_settings:delSetting("opdshelf_sync")
state():saveSetting("pending", nil)
online = true
page_first = 120
p = open()
respond(200, { current = remote("KOBO-ID", 120) })
runScheduled()
respond(404, "<html>Not found</html>")
p:push{ force = true }
check(state():readSetting("pending").DOCHASH ~= nil, "a 404 page from a proxy keeps the position in the queue")
respond(200, "<html>Sign in to the Wi-Fi</html>")
p:flush()
check(state():readSetting("pending").DOCHASH ~= nil, "so does a captive portal answering 200 with a page")
respond(403, "")
p:flush()
check(state():readSetting("pending").DOCHASH ~= nil, "and a 403")
respond(400, { error = "Not a document id" })
p:flush()
check(next(state():readSetting("pending")) == nil, "OPDShelf's own 400 drops it")
p:onCloseDocument()

-- 15. A file replaced by another one gets its own id
state():saveSetting("live", false)
doc_settings:saveSetting("opdshelf_sync", { synced = { timestamp = 1, device_id = "x", progress = "p" } })
local util_lib = require("util")
util_lib.partialMD5 = function() return "OTHERHASH" end
page_first = 10
p = open()
check(p.document == "OTHERHASH", "the id is worked out from the file, not taken from the sidecar")
check(doc_settings:readSetting("partial_md5_checksum") == "OTHERHASH" and doc_settings:readSetting("opdshelf_sync") == nil,
    "and what the plugin knew of the old book is forgotten")
p:onCloseDocument()
util_lib.partialMD5 = nil
doc_settings:saveSetting("partial_md5_checksum", "DOCHASH")

-- 16. Highlights: what is agreed on, what the server lost, what cannot be placed
do
    local Notes = dofile(plugin_dir .. "/opdshelf_notes.lua")
    local function item(id, note)
        return { opdshelf_id = id, text = "text of " .. id, note = note, color = "yellow", drawer = "lighten",
            pos0 = xp(1), pos1 = xp(2), datetime = "2026-11-01 10:00:00" }
    end
    local extra = function() return { device = "Kobo", device_id = "KOBO-ID" } end
    -- A highlight agreed on that the server no longer has (another server, a lost file) goes out again
    local mine = item("h1")
    local snapshot = { h1 = { sig = Notes.signature(mine), updated = 10 } }
    check(#Notes.outgoing({ mine }, snapshot, extra) == 0, "an agreed highlight is not sent")
    Notes.merge({ mine }, {}, snapshot, false)
    check(#Notes.outgoing({ mine }, snapshot, extra) == 0, "a partial list (a live event) does not make it forget")
    Notes.merge({ mine }, {}, snapshot, true)
    local out = Notes.outgoing({ mine }, snapshot, extra)
    check(#out == 1 and out[1].id == "h1", "the server's full list without it makes it go out again")
    -- One of another device that is not in this book is not searched for again, until it changes
    local theirs = { id = "w9", text = "elsewhere", color = "green", style = "lighten", pos0 = "/body/x", pos1 = "/body/y", updated = 20 }
    snapshot = {}
    local actions = Notes.merge({}, { theirs }, snapshot, true)
    check(#actions.add == 1, "a new highlight of another device is offered to place")
    snapshot[theirs.id] = { sig = Notes.signature(theirs), updated = theirs.updated, missing = true }
    check(#Notes.merge({}, { theirs }, snapshot, true).add == 0, "once it could not be placed it is not offered again")
    check(not Notes.track({}, snapshot, 30, function() return "x" end) and not snapshot.w9.deleted, "nor deleted for not being in the book")
    local changed = { id = "w9", text = "elsewhere", color = "red", style = "lighten", pos0 = "/body/x", pos1 = "/body/y", updated = 40 }
    check(#Notes.merge({}, { changed }, snapshot, true).add == 1, "but it is when the server's version changes")
end

-- 16b. Notes on words that are not highlighted: underlined here, still notes on the way back
do
    local Notes = dofile(plugin_dir .. "/opdshelf_notes.lua")
    local server = { id = "w5", kind = "note", text = "words", note = "**Idea**", color = "yellow", style = "underscore",
        pos0 = xp(1), pos1 = xp(2), updated = 50, created = 50 }
    local item = Notes.fromServer(server)
    check(item.drawer == "underscore" and item.opdshelf_kind == "note", "a note shows as an underline")
    check(Notes.signature(item) == Notes.signature(server), "and is agreed on as it is")
    local back = Notes.toServer(item, { device = "Kobo", device_id = "KOBO-ID" })
    check(back.kind == "note" and back.note == "**Idea**", "sent back as a note")
    item.drawer = "lighten"
    check(Notes.toServer(item, {}).kind == "highlight", "changing its style here makes it a highlight")
    check(Notes.signature(item) ~= Notes.signature(server), "which is a change to send")
    local plain = { opdshelf_id = "h3", text = "t", color = "yellow", drawer = "underscore", pos0 = xp(1), pos1 = xp(2) }
    check(Notes.toServer(plain, {}).kind == "highlight", "an underline made in KOReader stays a highlight")
    check(Notes.signature(plain) == table.concat({ xp(1), xp(2), "yellow", "underscore", "" }, "\1"),
        "highlights keep the signature they had, so nothing is sent again after updating")
end

-- 17. Highlights with a clock that is wrong: times are compared in the server's clock
do
    local Notes = dofile(plugin_dir .. "/opdshelf_notes.lua")
    local function edited(note)
        return { opdshelf_id = "h1", text = "t", note = note, color = "yellow", drawer = "lighten",
            pos0 = xp(1), pos1 = xp(2), datetime = "2026-11-01 10:00:00" }
    end
    local function server(note, updated)
        return { id = "h1", text = "t", note = note, color = "yellow", style = "lighten", pos0 = xp(1), pos1 = xp(2), updated = updated }
    end
    local extra = function() return { device = "Kobo", device_id = "KOBO-ID" } end
    local base = os.time()
    for _i, skew in ipairs({ 3600, -3600 }) do
        -- The server's clock is `skew` behind this device's (the Kobo's is ahead when skew > 0)
        Notes.setOffset(-skew)
        local item = edited("from the Kobo")
        local agreed = { h1 = { sig = Notes.signature(edited(nil)), updated = base - 100 } }
        -- Edited on the Kobo at server time base; its clock says base + skew
        Notes.track({ item }, agreed, base + skew, function() return "x" end)
        check(item.opdshelf_updated == base, "the change is kept in the server's time (" .. skew .. ")")
        -- The web changed it later, by the server's clock
        local actions = Notes.merge({ item }, { server("from the web", base + 300) }, agreed, true)
        check(#actions.update == 1, "the later change on the web wins, whatever the Kobo's clock (" .. skew .. ")")
        -- And an earlier one on the web does not undo the Kobo's
        item = edited("from the Kobo")
        agreed = { h1 = { sig = Notes.signature(edited(nil)), updated = base - 100 } }
        Notes.track({ item }, agreed, base + skew, function() return "x" end)
        actions = Notes.merge({ item }, { server("from the web", base - 30) }, agreed, true)
        check(#actions.update == 0, "an earlier change on the web does not undo it (" .. skew .. ")")
        local out = Notes.outgoing({ item }, agreed, extra)
        check(#out == 1 and out[1].updated == base + skew, "it is sent in the Kobo's own clock for the server to correct (" .. skew .. ")")
    end
    Notes.setOffset(0)
    -- The server says it kept another version: that one is taken, without comparing times
    local item = edited("from the Kobo")
    item.opdshelf_updated = base + 5000
    local agreed = { h1 = { sig = Notes.signature(edited(nil)), updated = base - 100 } }
    local actions = Notes.merge({ item }, { server("from the web", base) }, agreed, true, { h1 = true })
    check(#actions.update == 1 and agreed.h1.updated == base, "the server's version wins when it says it kept it")
    -- Also a deletion made here that lost to a later edit elsewhere
    agreed = { h1 = { sig = "x", updated = base - 100, deleted = true, deleted_at = base + 5000 } }
    actions = Notes.merge({}, { server("from the web", base) }, agreed, true, { h1 = true })
    check(#actions.add == 1, "a deletion that lost brings the highlight back")
end

-- 18. A book downloaded again does not lose the one that is there if it cannot be put in place
do
    local base = os.tmpname()
    os.remove(base)
    os.execute("mkdir -p '" .. base .. "'")
    local file = base .. "/book.epub"
    local function put(path, text) local f = assert(io.open(path, "wb")) f:write(text) f:close() end
    local function get(path) local f = io.open(path, "rb") if not f then return nil end local t = f:read("*a") f:close() return t end
    put(file, "old copy")
    respond(200, "new copy")
    local ok = p.client:download("https://books.example/download/book.epub", file)
    check(ok and get(file) == "new copy" and not get(file .. ".old") and not get(file .. ".part"), "the new book replaces it and nothing is left over")
    -- The new file cannot be moved (here the .part is gone): the old one is still there
    respond(200, "other copy")
    local real_rename = os.rename
    os.rename = function(from, to) if from:match("%.part$") then return nil, "no space left" end return real_rename(from, to) end
    ok = p.client:download("https://books.example/download/book.epub", file)
    os.rename = real_rename
    check(ok == false and get(file) == "new copy" and not get(file .. ".old"), "when it cannot be put in place the one there is kept")
    os.execute("rm -rf '" .. base .. "'")
end

-- Every text of the plugin speaks Spanish
local missing = {}
-- 13. Finished books: KOReader's "Finished" status is synced as a mark
state():saveSetting("live", false)
doc_settings:delSetting("opdshelf_sync")
doc_settings:delSetting("summary")
state():saveSetting("pending", nil)
state():saveSetting("pending_marks", nil)
online = true
page_first = 100
p = open()
respond(200, { current = remote("KOBO-ID", 100) })
runScheduled()
local before_marks = #requests
doc_settings:saveSetting("summary", { status = "complete" })
respond(200, { marks = { DOCHASH = { state = "read", at = os.time() } }, server_time = os.time() })
p:onCloseDocument()
local mark_put
for i = before_marks + 1, #requests do if requests[i].url:match("/api/marks$") then mark_put = requests[i] end end
check(mark_put and mark_put.method == "PUT" and mark_put.body.documents[1] == "DOCHASH" and mark_put.body.state == "read"
    and mark_put.body.at and mark_put.body.sent_at, "marking the book Finished in KOReader sends a read mark")
check(next(state():readSetting("pending_marks")) == nil, "and the queue is empty once the server took it")

-- Not finished any more, read to 25 %: the mark is cleared (no state), not set to unread
p = open()
respond(200, { current = remote("KOBO-ID", 100), mark = { state = "read", at = os.time() - 5 } })
runScheduled()
doc_settings:saveSetting("summary", { status = "reading" })
respond(200, { marks = {}, server_time = os.time() })
p:onCloseDocument()
mark_put = nil
for i = #requests, 1, -1 do if requests[i].url:match("/api/marks$") then mark_put = requests[i] break end end
check(mark_put and mark_put.body.state == nil and mark_put.body.documents[1] == "DOCHASH", "no longer Finished below the threshold clears the mark")

-- A 404 from a proxy (the server is restarting) keeps the mark in the queue
doc_settings:delSetting("opdshelf_sync")
doc_settings:saveSetting("summary", { status = "complete" })
p = open()
respond(200, { current = remote("KOBO-ID", 100) })
runScheduled()
respond(404, "<html>Not found</html>")
p:onCloseDocument()
check(state():readSetting("pending_marks").DOCHASH and state():readSetting("pending_marks").DOCHASH.state == "read", "a 404 in HTML keeps the mark to send later")
respond(200, { marks = { DOCHASH = { state = "read", at = os.time() } }, server_time = os.time() })
p:flush()
check(next(state():readSetting("pending_marks")) == nil, "and it is sent when the network is back")

-- The server's marks are applied to the open book
doc_settings:delSetting("opdshelf_sync")
doc_settings:saveSetting("summary", { status = "reading" })
state():saveSetting("pending_marks", nil)
p = open()
respond(200, { current = remote("KOBO-ID", 100), mark = { state = "read", at = os.time() } })
runScheduled()
check(doc_settings:readSetting("summary").status == "complete", "a book marked as read elsewhere is Finished here")
p:onStreamEvent("marks", cjson.encode({ document = "DOCHASH", mark = { state = "unread", at = os.time() + 10 } }))
check(doc_settings:readSetting("summary").status == "reading", "and no longer when it is marked as unread")
p:onStreamEvent("marks", cjson.encode({ document = "DOCHASH", mark = { state = "read", at = os.time() + 20 } }))
check(doc_settings:readSetting("summary").status == "complete", "marked as read again")
p:onStreamEvent("marks", cjson.encode({ document = "DOCHASH", cleared_at = os.time() + 30 }))
check(doc_settings:readSetting("summary").status == "reading", "a cleared mark also unfinishes it")
p:onStreamEvent("marks", cjson.encode({ document = "DOCHASH", mark = { state = "read", at = os.time() + 5 } }))
check(doc_settings:readSetting("summary").status == "reading", "an older mark changes nothing")
p:onCloseDocument()

local I18n = dofile(plugin_dir .. "/opdshelf_i18n.lua")
for _i, name in ipairs({ "main", "opdshelf_browser", "opdshelf_home", "opdshelf_kindle", "opdshelf_catalog", "opdshelf_menu", "opdshelf_notes", "opdshelf_update", "opdshelf_sync", "opdshelf_client", "opdshelf_stream" }) do
    local f = io.open(plugin_dir .. "/" .. name .. ".lua")
    if f then
        local source = f:read("*a")
        f:close()
        -- Each _("...") with a whole literal inside, escapes read as Lua reads them
        local at = 1
        while true do
            local s, e = source:find('[^%w_]_%("', at)
            if not s then break end
            local i, closed = e + 1, nil
            while i <= #source do
                local c = source:sub(i, i)
                if c == "\\" then i = i + 2
                elseif c == '"' then closed = i break
                else i = i + 1 end
            end
            if closed and source:sub(closed + 1, closed + 1) == ")" then
                local literal = source:sub(e + 1, closed - 1)
                local text = loadstring('return "' .. literal .. '"')()
                if not I18n.es[text] then missing[#missing + 1] = name .. ": " .. literal end
            end
            at = (closed or e) + 1
        end
    end
end
-- Holding a single word opens the dictionary: the button is there too
do
    page_first = 60
    p = open()
    local spec = dict_buttons.opdshelf_last_position
    local closed = 0
    local popup = { highlight = { selected_text = { pos0 = xp(63), pos1 = xp(64), text = "w63" } } }
    popup.onClose = function() closed = closed + 1 popup.highlight.selected_text = nil end
    check(spec.show_func(popup) and not spec.show_func({}), "in the dictionary, only for a word held in the book")
    respond(200, { accepted = true, current = remote("KOBO-ID", 63) })
    spec.callback(popup)
    check(closed == 1 and last().body.manual and last().body.progress == xp(63) and p.point == xp(63), "sets the word as the last position and closes the dictionary")
    local rows = { { "own" } }
    p:onDictButtonsReady({}, rows)
    check(#rows == 1, "older KOReader: nothing without a word of the book")
    popup.highlight.selected_text = { pos0 = xp(64), text = "w64" }
    p:onDictButtonsReady(popup, rows)
    check(#rows == 2 and rows[1][1].id == "opdshelf_last_position", "older KOReader: a row of its own")
    page_first = 100
    local jump = p:bookItems()[3]
    check(jump.enabled_func(), "the menu offers a jump when a point is saved")
    jump.callback()
    check(page_first == 63 and went_back_from == 100, "goes to the last position set, and can go back")
    check(events[#events].args[2] == nil, "the jump leaves drawing the marker to the plugin")
    local count = #events
    p.point = xp(999)
    p:onOPDShelfPoint()
    check(#events == count and not jump.enabled_func(), "a stale position cannot move the reader")
    p.point = nil
    p:onOPDShelfPoint()
    check(#events == count and shown[#shown].text:match("No last position set"), "says when there is none")
    respond(200, { accepted = false, current = remote("Phone", 150) })
    shown = {}
    rows[1][1].callback()
    for _, message in ipairs(shown) do
        check(not message.text:find("Last position set", 1, true), "no success notification for a rejected mark")
    end
end

-- The point drawn on the page: a bar before the first word, a line under it and an arrow in the margin
local Point = dofile(plugin_dir .. "/opdshelf_point.lua")
local spot = Point.layout({ x = 100, y = 40, w = 30, h = 20 }, 3, 30)
check(spot.bar.x + spot.bar.w == 99 and spot.bar.y == 40 and spot.bar.h == 20, "the bar is just before the word, as tall as its line")
check(spot.foot.x == spot.bar.x and spot.foot.x + spot.foot.w == 130 and spot.foot.y + spot.foot.h == 60, "a line under that word only")
check(spot.arrow.x >= 0 and spot.arrow.x + spot.arrow.w < 30 and spot.arrow.y == 40 and spot.arrow.h == 20, "an arrow in the margin, on that line")
spot = Point.layout({ x = 30, y = 40, w = 30, h = 20 }, 3, 30)
check(spot.arrow.x + spot.arrow.w < spot.bar.x, "never over the bar, at the start of a line")
check(Point.layout({ x = 100, y = 40, w = 30, h = 20 }, 3, 5).arrow == nil, "no arrow without room for it")
check(Point.layout({ x = 1, y = 0, w = 10, h = 20 }, 3).bar.x == 0, "never off the screen")
check(Point.layout({ x = 1, y = 0, w = 0, h = 0 }, 3) == nil, "nothing for an empty box")

check(#missing == 0, "every text has its Spanish version" .. (#missing > 0 and (":\n  " .. table.concat(missing, "\n  ")) or ""))

print("all good")
