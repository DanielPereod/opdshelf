--[[--
OPDShelf for KOReader.

- Syncs reading positions with an OPDShelf server in real time, with its own
  protocol (no need for KOReader's Progress sync): the position is sent a few
  seconds after each page turn, kept while offline, and changes made on other
  devices arrive at once over a live connection while the book is open.
- Resolves conflicts: a device that is further ahead can move the book there
  by itself, one that is behind asks, and when two devices both read since
  they last agreed (for example one of them offline) it lets you choose.
- "Set as last position" when holding a word or selecting text sends the
  exact place, so every device opens the book right there.
- Highlights and notes sync with the web reader and the Android app, live
  while the book is open: made, changed or deleted on any device.
- A library browser for the server's OPDS catalog, with covers as a list or
  a grid, search, book details and downloads.
- A home screen that can replace KOReader's start screen: the book to
  continue, the books started on any device, the newest books on the server
  and KOReader's own screens one tap away.
- Comes set up when downloaded from the server's panel, updates itself from
  the server, and has a status screen with what is waiting to be sent.

@module koplugin.opdshelf
--]]

local ButtonDialog = require("ui/widget/buttondialog")
local ConfirmBox = require("ui/widget/confirmbox")
local DataStorage = require("datastorage")
local Device = require("device")
local Dispatcher = require("dispatcher")
local Event = require("ui/event")
local InfoMessage = require("ui/widget/infomessage")
local InputDialog = require("ui/widget/inputdialog")
local JSON = require("json")
local LuaSettings = require("luasettings")
local MultiConfirmBox = require("ui/widget/multiconfirmbox")
local MultiInputDialog = require("ui/widget/multiinputdialog")
local NetworkMgr = require("ui/network/manager")
local Notification = require("ui/widget/notification")
local UIManager = require("ui/uimanager")
local WidgetContainer = require("ui/widget/container/widgetcontainer")
local logger = require("logger")
local util = require("util")
local Client = require("opdshelf_client")
local Stream = require("opdshelf_stream")
local Notes = require("opdshelf_notes")
local Point = require("opdshelf_point")
local Sync = require("opdshelf_sync")
local Update = require("opdshelf_update")
local T = require("ffi/util").template
local _ = require("opdshelf_i18n")

-- Words of text saved before and after a position, to find it again if the
-- xpointer does not lead to the same words in another reader
local CONTEXT_WORDS = 8
local HIGHLIGHT_SECONDS = 6
-- Seconds after the last page turn before the position is sent
local PUSH_DELAY = 3
-- How often the live connection is read while a book is open
local STREAM_POLL = 2
-- Read this far, a book counts as finished (the server's threshold)
local FINISHED_AT = 0.99
-- Seconds after changing highlights before they are sent
local NOTES_DELAY = 2
-- Waits before reconnecting the live connection, in seconds
local RETRY = { 5, 15, 30, 60, 120, 300 }

local OPDShelf = WidgetContainer:extend{
    name = "opdshelf",
    is_doc_only = false,
}

-- Cuts a UTF-8 string to at most `max` bytes without splitting a character.
local function utf8Head(s, max)
    if #s <= max then return s end
    local cut = max
    while cut > 0 do
        local byte = s:byte(cut + 1)
        if not byte or byte < 0x80 or byte >= 0xC0 then break end
        cut = cut - 1
    end
    return s:sub(1, cut)
end

-- Set when the home screen is asked for from a book, to show it in the file browser that follows
local home_requested = false
-- Updates are looked for once each time KOReader starts, when there is a connection
local update_checked = false
-- Seconds after starting before looking for an update
local UPDATE_DELAY_SECONDS = 10
-- After "Later", KOReader's starts do not ask again for this long (the menu still does)
local UPDATE_SNOOZE = 3 * 24 * 3600

local function urlEncode(s)
    return (tostring(s):gsub("[^%w%-%._~]", function(c) return string.format("%%%02X", c:byte()) end))
end

local function percent(value)
    return T(_("%1 %"), math.floor((value or 0) * 100 + 0.5))
end

function OPDShelf:init()
    OPDShelf.instance = self
    self.state = LuaSettings:open(DataStorage:getSettingsDir() .. "/opdshelf.lua")
    self.device_id = G_reader_settings:readSetting("device_id")
    self:applySetup()
    self:migrateAccount()
    self:makeClient()
    self:onDispatcherRegisterActions()
    if self.ui.menu then
        self.ui.menu:registerToMainMenu(self)
    end
    if not self.ui.document then
        self:patchFileManager()
        if not update_checked then
            UIManager:scheduleIn(UPDATE_DELAY_SECONDS, function() self:autoCheckForUpdate() end)
        end
    end
    if self.ui.highlight and self.ui.document then
        -- KOReader orders selection actions by their key.
        self.ui.highlight:addToHighlightDialog("00_opdshelf_last_position", function(highlight)
            return {
                text = _("Set as last position"),
                show_in_highlight_dialog_func = function()
                    return not highlight.ui.document.info.has_pages
                end,
                callback = function()
                    local selected = highlight.selected_text
                    highlight:onClose()
                    self:setLastPosition(selected)
                end,
            }
        end)
        -- Holding a single word opens the dictionary instead of that menu
        if self.ui.dictionary and self.ui.dictionary.addToDictButtons then
            self.ui.dictionary:addToDictButtons({
                id = "opdshelf_last_position",
                text = _("Set as last position"),
                conditional = true, -- a row of its own, whatever buttons were chosen
                show_func = function(popup) return self:popupSelection(popup) ~= nil end,
                callback = function(popup) self:setFromPopup(popup) end,
            })
        end
    end
end

--- Return the original reflowable book selection, or nil for a separate lookup.
function OPDShelf:popupSelection(popup)
    local selected = popup and popup.highlight and popup.highlight.selected_text
    if not self:hasBook() or self.ui.document.info.has_pages then return nil end
    if not selected or type(selected.pos0) ~= "string" then return nil end
    return selected
end

--- Capture the selection before the dictionary clears it.
function OPDShelf:setFromPopup(popup)
    local selected = self:popupSelection(popup)
    popup:onClose()
    self:setLastPosition(selected)
end

--- Add a dictionary action on KOReader versions without addToDictButtons.
function OPDShelf:onDictButtonsReady(popup, buttons)
    if not self:popupSelection(popup) then return end
    table.insert(buttons, 1, { {
        id = "opdshelf_last_position",
        text = _("Set as last position"),
        callback = function() self:setFromPopup(popup) end,
    } })
end

--- Open Home before the first file browser repaint, including after closing a book.
function OPDShelf:onShow()
    if self.ui.document or not self.ui.file_chooser then return end
    local wanted = home_requested or self:launcherEnabled()
    home_requested = false
    if wanted then self:showHome() end
end

function OPDShelf:onDispatcherRegisterActions()
    Dispatcher:registerAction("opdshelf_home", {
        category = "none", event = "OPDShelfHome", title = _("OPDShelf home"), general = true,
    })
    Dispatcher:registerAction("opdshelf_library", {
        category = "none", event = "OPDShelfLibrary", title = _("OPDShelf library"), general = true,
    })
    Dispatcher:registerAction("opdshelf_sync", {
        category = "none", event = "OPDShelfSync", title = _("OPDShelf: sync this book now"), reader = true,
    })
    Dispatcher:registerAction("opdshelf_point", {
        category = "none", event = "OPDShelfPoint", title = _("OPDShelf: go to the last position set"), reader = true,
    })
end

-- ---------------------------------------------------------------------------
-- Account

-- The plugin's folder
function OPDShelf:pluginDir()
    if self.path then return self.path end
    return (debug.getinfo(1, "S").source or ""):match("^@(.*)/[^/]*$")
end

-- A plugin downloaded from the server's panel comes with its address and login
function OPDShelf:applySetup()
    local dir = self:pluginDir()
    local path = dir and dir .. "/opdshelf_setup.json"
    local file = path and io.open(path, "r")
    if not file then return end
    local text = file:read("*a")
    file:close()
    -- It holds the password: read once
    os.remove(path)
    local ok, setup = pcall(JSON.decode, text)
    if not ok or type(setup) ~= "table" or type(setup.server) ~= "string" then return end
    -- An account that is already set up stays, unless the server turned it down (the password was
    -- changed there and this is the plugin downloaded again with the new one)
    if (self.state:readSetting("server") or "") ~= "" and (self.state:readSetting("password") or "") ~= ""
        and not self.state:readSetting("auth_rejected") then
        return
    end
    local function text_or_nil(v) return type(v) == "string" and v or nil end
    self.state:saveSetting("auth_rejected", nil)
    self.state:saveSetting("server", setup.server)
    self.state:saveSetting("username", text_or_nil(setup.username))
    self.state:saveSetting("password", text_or_nil(setup.password))
    self.state:flush()
end

-- Kept for the status screen
function OPDShelf:noteError(text)
    self.state:saveSetting("last_error", { text = text, time = os.time() })
    self.state:flush()
end

-- The first time, take the server and user from Progress sync if it pointed to OPDShelf
function OPDShelf:migrateAccount()
    if self.state:readSetting("server") then return end
    local kosync = LuaSettings:open(DataStorage:getSettingsDir() .. "/kosync.lua"):readSetting("settings") or {}
    local server = kosync.custom_server
    if type(server) == "string" and server:match("/kosync/*$") then
        self.state:saveSetting("server", (server:gsub("/kosync/*$", "")))
        self.state:saveSetting("username", kosync.username)
        self.state:flush()
    end
end

function OPDShelf:makeClient()
    self.client = Client.new{
        server = self.state:readSetting("server") or "",
        username = self.state:readSetting("username"),
        password = self.state:readSetting("password"),
        -- What the server answers to the account, to know when it has been turned down
        on_code = function(code) self:noteAuthCode(code) end,
    }
end

-- Remembers whether the server accepts the account: a setup from the panel replaces one it rejects
function OPDShelf:noteAuthCode(code)
    local rejected = self.state:readSetting("auth_rejected") and true or false
    if code == 401 and not rejected then
        self.state:saveSetting("auth_rejected", true)
        self.state:flush()
    elseif code == 200 and rejected then
        self.state:saveSetting("auth_rejected", nil)
        self.state:flush()
    end
end

function OPDShelf:deviceName()
    return self.state:readSetting("device_name") or Device.model
end

function OPDShelf:ready()
    return self.client:configured() and (self.state:readSetting("password") or "") ~= ""
end

function OPDShelf:editAccount(done)
    local dialog
    dialog = MultiInputDialog:new{
        title = _("OPDShelf server"),
        fields = {
            {
                description = _("Server address"),
                text = self.state:readSetting("server") or "",
                hint = "https://books.example.com",
            },
            {
                description = _("Username"),
                text = self.state:readSetting("username") or "",
                hint = _("Username"),
            },
            {
                description = _("Password"),
                text = self.state:readSetting("password") or "",
                text_type = "password",
                hint = _("Password"),
            },
        },
        buttons = { {
            { text = _("Cancel"), id = "close", callback = function() UIManager:close(dialog) end },
            { text = _("Save"), callback = function()
                local fields = dialog:getFields()
                UIManager:close(dialog)
                local server = util.trim(fields[1] or ""):gsub("/+$", ""):gsub("/kosync$", "")
                if server ~= "" and not server:match("^https?://") then
                    server = "http://" .. server
                end
                self.state:saveSetting("server", server)
                self.state:saveSetting("username", util.trim(fields[2] or ""))
                self.state:saveSetting("password", fields[3] or "")
                self.state:flush()
                self:makeClient()
                NetworkMgr:runWhenOnline(function() self:checkAccount(done) end)
            end },
        } },
    }
    UIManager:show(dialog)
    dialog:onShowKeyboard()
end

function OPDShelf:checkAccount(done)
    local code, body = self.client:json_request("GET", "/api/progress/0")
    local text
    if code == 200 or code == 400 then
        text = _("Connected to OPDShelf.")
        self:stopStream()
        if self:hasBook() then
            self:pull("open")
            self:startStream()
        end
        if done then done() end
    elseif code == 401 then
        text = _("The server did not accept the username or password.")
    elseif code then
        text = T(_("This does not look like an OPDShelf server (it answered %1)."), code)
    else
        text = T(_("Cannot reach the server: %1"), tostring(body))
    end
    if code ~= 200 and code ~= 400 then self:noteError(text) end
    UIManager:show(InfoMessage:new{ text = text, timeout = 4 })
end

-- Runs `action` once the account is set up, asking for it first if needed
function OPDShelf:withAccount(action)
    if self:ready() then
        action()
    else
        self:editAccount(action)
    end
end

-- ---------------------------------------------------------------------------
-- Positions

function OPDShelf:hasBook()
    return self.ui.document ~= nil and self.document ~= nil
end

function OPDShelf:docState()
    if not self.doc_state then
        self.doc_state = self.ui.doc_settings:readSetting("opdshelf_sync") or {}
    end
    return self.doc_state
end

function OPDShelf:saveDocState()
    self.ui.doc_settings:saveSetting("opdshelf_sync", self.doc_state)
end

function OPDShelf:digest()
    local stored = self.ui.doc_settings:readSetting("partial_md5_checksum")
    local file = self.ui.document and self.ui.document.file
    if file then
        -- Worked out from the file, not trusted from the sidecar: a file replaced by another
        -- edition (or by a book of the same name) keeps the id of the one that was there
        local ok, actual = pcall(util.partialMD5, file)
        if ok and type(actual) == "string" and actual ~= "" then
            if stored and stored ~= actual then
                -- Another book: nothing of what the plugin knows of the old one applies
                self.ui.doc_settings:saveSetting("partial_md5_checksum", actual)
                for _i, key in ipairs({ "opdshelf_sync", "opdshelf_notes", "opdshelf_mark", "opdshelf_point" }) do
                    self.ui.doc_settings:delSetting(key)
                end
                self.doc_state = nil
                self.notes_snapshot = nil
            end
            return actual
        end
    end
    return stored
end

function OPDShelf:serverNow()
    return os.time() + (self.server_offset or 0)
end

function OPDShelf:noteServerTime(body)
    if type(body) == "table" and type(body.server_time) == "number" then
        self.server_offset = body.server_time - os.time()
        Notes.setOffset(self.server_offset)
    end
end

-- Text around a position
function OPDShelf:contextAt(xp)
    local doc = self.ui.document
    local first, last = xp, xp
    for i = 1, CONTEXT_WORDS do -- luacheck: no unused
        local previous = doc:getPrevVisibleWordStart(first)
        if not previous then break end
        first = previous
    end
    for i = 1, CONTEXT_WORDS do -- luacheck: no unused
        local following = doc:getNextVisibleWordEnd(last)
        if not following then break end
        last = following
    end
    return {
        before = first ~= xp and doc:getTextFromXPointers(first, xp) or "",
        after = last ~= xp and doc:getTextFromXPointers(xp, last) or "",
    }
end

function OPDShelf:percentageAt(xp)
    local doc = self.ui.document
    local ok, pos = pcall(doc.getPosFromXPointer, doc, xp)
    local height = doc.info and doc.info.doc_height
    if ok and pos and height and height > 0 then
        return math.max(0, math.min(1, pos / height))
    end
    return self.ui.rolling and self.ui.rolling:getLastPercent() or 0
end

--- Where the reader is now: progress (xpointer or page) and percentage.
function OPDShelf:position()
    local doc = self.ui.document
    if doc.info.has_pages then
        return tostring(self.ui.paging:getLastProgress()), self.ui.paging:getLastPercent() or 0
    end
    -- While a point set by hand is on screen, it is the position, not the top of the page
    if self.mark and doc:isXPointerInCurrentPage(self.mark) then
        return self.mark, self:percentageAt(self.mark)
    end
    return self.ui.rolling:getLastProgress(), self.ui.rolling:getLastPercent() or 0
end

function OPDShelf:validXPointer(xp)
    if type(xp) ~= "string" or xp:sub(1, 1) ~= "/" then return false end
    local doc = self.ui.document
    if not doc.isXPointerInDocument then return true end
    local ok, valid = pcall(doc.isXPointerInDocument, doc, xp)
    return ok and valid
end

-- The text of a position without its spaces, to compare it between readers
local function squash(s) return (type(s) == "string" and s or ""):gsub("%s+", "") end

--- Where a position from another device is in this book. The xpointer when the
-- saved text follows it; otherwise the place nearest to it where that text is.
-- Readers build the document a little differently (and older apps numbered
-- chapters otherwise), so a path alone can lead to other words.
-- Returns nil when neither the xpointer nor the text can be found.
function OPDShelf:locate(record)
    local xp = record.progress
    local valid = self:validXPointer(xp)
    local context = type(record.context) == "table" and record.context or {}
    local after = type(context.after) == "string" and context.after ~= "" and context.after
        or type(context.selected) == "string" and context.selected or ""
    local want = squash(after)
    if #want < 6 then return valid and xp or nil end
    if valid then
        local ok, here = pcall(self.contextAt, self, xp)
        if ok and squash(here.after):sub(1, 8) == want:sub(1, 8) then return xp end
    end
    local doc = self.ui.document
    if not doc.findAllText then return valid and xp or nil end
    local first = {}
    for word in after:gmatch("%S+") do
        first[#first + 1] = word
        if #first == 6 then break end
    end
    local ok, hits = pcall(doc.findAllText, doc, table.concat(first, " "), false, 0, 200, false)
    if not ok or type(hits) ~= "table" or #hits == 0 then return valid and xp or nil end
    local height = doc.info and doc.info.doc_height or 0
    local near = (record.percentage or 0) * height
    if valid then
        local got, pos = pcall(doc.getPosFromXPointer, doc, xp)
        if got and pos then near = pos end
    end
    local best, distance
    for _, hit in ipairs(hits) do
        local got, pos = pcall(doc.getPosFromXPointer, doc, hit.start)
        local d = got and pos and math.abs(pos - near) or math.huge
        if not best or d < distance then best, distance = hit.start, d end
    end
    return best
end

--- Whether a position from the server is on the page shown now.
function OPDShelf:showing(record)
    if type(record) ~= "table" or type(record.progress) ~= "string" then return false end
    local doc = self.ui.document
    if doc.info.has_pages then
        return tonumber(record.progress) == self.ui.paging:getLastProgress()
    end
    if self:validXPointer(record.progress) then
        return doc:isXPointerInCurrentPage(record.progress)
    end
    local here = select(2, self:position())
    return math.abs((record.percentage or 0) - here) < 0.002
end

--- Goes to a position from the server.
function OPDShelf:goTo(record)
    self.following = record
    self.following_at = nil
    local doc = self.ui.document
    local xp = not doc.info.has_pages and self:locate(record)
    if doc.info.has_pages then
        local page = tonumber(record.progress)
        if page then
            self.ui:handleEvent(Event:new("GotoPage", page))
        else
            self.ui:handleEvent(Event:new("GotoPercent", (record.percentage or 0) * 100))
        end
    elseif xp then
        if record.manual then
            self:setMark(xp)
            local selected = type(record.context) == "table" and record.context.selected or ""
            self.pending_highlight = { xp = xp, selected = selected }
        end
        self.ui:handleEvent(Event:new("GotoXPointer", xp, xp))
    else
        -- The page reached may not contain the exact percentage: its first page change is ours
        self.following_at = os.time()
        self.ui:handleEvent(Event:new("GotoPercent", (record.percentage or 0) * 100))
    end
    self:agree(record)
end

-- This device and the server now agree on `record`
function OPDShelf:agree(record)
    local state = self:docState()
    state.synced = { timestamp = record.timestamp, device_id = record.device_id, progress = record.progress }
    state.moved = false
    self.last_sent = self:position()
    self:saveDocState()
end

-- The server's position was seen and left aside; turning a page makes ours win
function OPDShelf:dismiss(record)
    local state = self:docState()
    state.synced = { timestamp = record.timestamp, device_id = record.device_id, progress = record.progress }
    self:saveDocState()
end

function OPDShelf:describe(record)
    local device = record.device ~= "" and record.device or _("another device")
    return T(_("%1: %2, %3"), device, percent(record.percentage), Sync.ago(record.timestamp, self:serverNow(), _, T))
end

function OPDShelf:closePrompt()
    if self.prompt then
        UIManager:close(self.prompt)
        self.prompt = nil
    end
end

--- Acts on the server's position of the open book.
function OPDShelf:handleRemote(remote, reason)
    if not self:hasBook() or self.closed then return end
    self:adoptPoint(remote)
    local state = self:docState()
    local here = select(2, self:position())
    local action = Sync.decide{
        remote = remote,
        me = self.device_id,
        synced = state.synced,
        moved = state.moved or (self.state:readSetting("pending") or {})[self.document] ~= nil,
        showing = self:showing(remote),
        ahead = type(remote) == "table" and (remote.percentage or 0) > here,
        reason = reason,
        idle = self.last_move and (os.time() - self.last_move) or nil,
        forward = self.state:readSetting("forward") or "jump",
        backward = self.state:readSetting("backward") or "ask",
    }
    logger.dbg("OPDShelf: server position", reason, action)
    if action == "none" then
        if type(remote) == "table" and remote.progress then
            if remote.manual and remote.device_id ~= self.device_id and self:showing(remote)
                    and not (state.synced and state.synced.timestamp == remote.timestamp) then
                -- A point set on another device on this very page: show where it is
                self:goTo(remote)
                UIManager:nextTick(function() self:showMark() end)
            elseif remote.device_id == self.device_id or self:showing(remote) then
                -- Same place: agreed. Our own position coming back: only seen
                if self:showing(remote) then self:agree(remote) else self:dismiss(remote) end
            elseif reason ~= "manual" then
                self:dismiss(remote)
            end
        end
        if reason == "manual" then
            UIManager:show(InfoMessage:new{ text = _("This book is up to date."), timeout = 2 })
        end
    elseif action == "push" then
        -- Not while the reader is choosing between this position and another one
        if not self.prompt then self:push{ force = true } end
    elseif action == "jump" then
        self:goTo(remote)
        Notification:notify(T(_("Continuing from %1"), self:describe(remote)), Notification.SOURCE_ALWAYS_SHOW)
    elseif action == "ask" then
        self:ask(remote)
    elseif action == "conflict" then
        self:askConflict(remote)
    end
end

function OPDShelf:ask(remote)
    self:closePrompt()
    -- Asked once: the same position does not ask again
    self:dismiss(remote)
    local text
    if remote.manual then
        text = T(_("A point to continue this book from was set on %1. Go there?"), self:describe(remote))
    else
        local here = select(2, self:position())
        text = (remote.percentage or 0) >= here
            and T(_("Further ahead on %1. Go there?"), self:describe(remote))
            or T(_("Behind on %1. Go back there?"), self:describe(remote))
    end
    self.prompt = ConfirmBox:new{
        text = text,
        ok_text = _("Go"),
        cancel_text = _("Stay here"),
        ok_callback = function()
            self.prompt = nil
            self:goTo(remote)
        end,
        cancel_callback = function()
            self.prompt = nil
            -- Other devices will continue from here
            self:push{ force = true, now = true }
        end,
    }
    UIManager:show(self.prompt)
end

function OPDShelf:askConflict(remote)
    self:closePrompt()
    self:dismiss(remote)
    local here = select(2, self:position())
    local state = self:docState()
    local read_here = self.last_move or state.read_at
    self.prompt = MultiConfirmBox:new{
        text = T(_("This book was read here and on another device since they last synced.\n\nHere: %1%2\n%3\n\nWhere do you want to continue?"),
            percent(here),
            read_here and (", " .. Sync.ago(read_here + (self.server_offset or 0), self:serverNow(), _, T)) or "",
            self:describe(remote)),
        choice1_text = _("Here"),
        choice1_callback = function()
            self.prompt = nil
            self:push{ force = true, now = true }
        end,
        choice2_text = remote.device ~= "" and remote.device or _("Other device"),
        choice2_callback = function()
            self.prompt = nil
            self:goTo(remote)
        end,
        cancel_callback = function()
            self.prompt = nil
        end,
    }
    UIManager:show(self.prompt)
end

--- Queues the current position and sends it.
-- opts.force: send it even if it did not change; opts.now: as read now (it wins);
-- opts.manual, opts.context: a point set by hand
function OPDShelf:push(opts)
    opts = opts or {}
    if not self:hasBook() or not self:ready() then return end
    self:syncStatus()
    local progress, percentage = self:position()
    if not progress then return end
    if not opts.force and progress == self.last_sent then return end
    -- The text there, so other readers can check they reach the same words
    local context = opts.context
    if not context and not self.ui.document.info.has_pages then
        local ok, around = pcall(self.contextAt, self, progress)
        if ok then context = around end
    end
    local pending = self.state:readSetting("pending") or {}
    pending[self.document] = {
        document = self.document,
        progress = progress,
        percentage = percentage,
        device = self:deviceName(),
        device_id = self.device_id,
        manual = opts.manual or nil,
        context = context,
        timestamp = (not opts.now and (self.last_move or self:docState().read_at)) or os.time(),
    }
    self.state:saveSetting("pending", pending)
    self.state:flush()
    self.last_sent = progress
    if NetworkMgr:isOnline() then
        return self:flush(opts.interactive)
    elseif opts.interactive then
        UIManager:show(InfoMessage:new{
            text = _("Saved. It will be sent when the device is online."),
            timeout = 3,
        })
    end
end

--- Sends the queued positions (each book keeps only its latest one).
function OPDShelf:flush(interactive)
    if self.flushing or not self:ready() then return false end
    self:flushMarks()
    local pending = self.state:readSetting("pending") or {}
    if next(pending) == nil then return false end
    self.flushing = true
    local failed, rejected, answer, why = false, false, nil, nil
    for document, item in pairs(pending) do
        item.sent_at = os.time()
        local code, body = self.client:putProgress(document, item)
        -- Only an answer from OPDShelf (JSON) counts as sent: a portal or proxy may answer 200 with a page
        if code == 200 and type(body) == "table" then
            pending[document] = nil
            self:noteServerTime(body)
            if document == self.document then answer = body end
        elseif code == 401 then
            rejected = true
            break
        elseif (code == 400 or code == 422) and type(body) == "table" and body.error then
            -- OPDShelf itself will never accept it. Any other failure (a proxy answering 403 or
            -- 404 while the server restarts, a server older than the plugin) is tried again
            logger.warn("OPDShelf: position rejected with", code)
            pending[document] = nil
        else
            failed = true
            why = code and ("HTTP " .. code) or tostring(body)
            break
        end
    end
    self.state:saveSetting("pending", pending)
    self.state:flush()
    self.flushing = false
    local handled = answer ~= nil
    if answer and type(answer.current) == "table" and self:hasBook() then
        if answer.accepted == false then
            -- Another device read further on in the meantime
            self:handleRemote(answer.current, "rejected")
        else
            local state = self:docState()
            state.synced = { timestamp = answer.current.timestamp, device_id = answer.current.device_id,
                progress = answer.current.progress }
            state.moved = false
            self:saveDocState()
        end
    end
    if rejected then
        self:noteError(_("The server did not accept the username or password."))
    elseif failed then
        self:noteError(T(_("Cannot reach the server: %1"), why))
    end
    if rejected then
        UIManager:show(InfoMessage:new{
            text = _("The OPDShelf server did not accept the username or password. Check them in OPDShelf → Server and account."),
        })
    elseif interactive and failed then
        UIManager:show(InfoMessage:new{ text = _("Cannot reach the server. It will be sent later."), timeout = 3 })
    elseif interactive and answer and answer.accepted == true then
        -- A line at the top, so the page and the mark stay in sight
        Notification:notify(_("Last position set. Other devices will open the book here."), Notification.SOURCE_ALWAYS_SHOW)
    end
    return handled
end

--- Asks the server for the book's position.
function OPDShelf:pull(reason)
    if not self:hasBook() or not self:ready() or not NetworkMgr:isOnline() then return end
    local code, body = self.client:getProgress(self.document)
    if code ~= 200 then
        self:noteError(code == 401 and _("The server did not accept the username or password.")
            or T(_("Cannot reach the server: %1"), code and ("HTTP " .. code) or tostring(body)))
    end
    if code == 401 then
        if reason == "manual" then
            UIManager:show(InfoMessage:new{ text = _("The server did not accept the username or password.") })
        end
        return
    elseif code ~= 200 or type(body) ~= "table" then
        if reason == "manual" then
            UIManager:show(InfoMessage:new{ text = _("Cannot reach the server."), timeout = 3 })
        end
        return
    end
    self:noteServerTime(body)
    self.history = body.history
    self:applyMark(body.mark)
    self:adoptPoint(body.point)
    self:handleRemote(body.current, reason)
end

--- Sends what is queued, then gets the server's position.
function OPDShelf:syncNow(reason)
    -- The answer to sending this book's position already says where it stands
    if not self:flush() then
        self:pull(reason)
    end
end

function OPDShelf:onOPDShelfSync()
    if not self:hasBook() then return end
    self:withAccount(function()
        NetworkMgr:runWhenOnline(function()
            if self:docState().moved then self:push{ force = true } end
            self:pull("manual")
        end)
    end)
    return true
end

-- A position set by hand from the text selection
function OPDShelf:setLastPosition(selected)
    local xp = selected and selected.pos0
    if type(xp) ~= "string" then return end
    self:withAccount(function()
        local context = self:contextAt(xp)
        context.selected = utf8Head(util.cleanupSelectedText(selected.text or ""), 200)
        context.before = utf8Head(context.before, 400)
        context.after = utf8Head(context.after, 400)
        -- Until this page is left, this point is the position instead of the top of the page
        self:setMark(xp)
        self:setPoint(xp)
        self:closePrompt()
        -- The mark is seen at once: sending it may take a while and nothing is painted meanwhile
        if UIManager.forceRePaint then UIManager:forceRePaint() end
        self:push{ force = true, now = true, manual = true, context = context, interactive = true }
    end)
end

--- Whether this book still contains the last manually saved position.
function OPDShelf:hasPoint()
    return self:hasBook() and not self.ui.document.info.has_pages and self:validXPointer(self.point)
end

--- Jump to the last manual point and preserve KOReader's back navigation.
function OPDShelf:onOPDShelfPoint()
    if not self:hasBook() then return end
    if not self:hasPoint() then
        UIManager:show(InfoMessage:new{
            text = _("No last position set in this book. Hold a word and choose Set as last position."),
            timeout = 4,
        })
        return true
    end
    if self.ui.link and self.ui.link.addCurrentLocationToStack then self.ui.link:addCurrentLocationToStack() end
    self.ui:handleEvent(Event:new("GotoXPointer", self.point))
    return true
end

-- The last point set by hand, drawn on the page until another one replaces it
function OPDShelf:setPoint(xp)
    if type(xp) ~= "string" or xp == self.point then return end
    self.point = xp
    self.ui.doc_settings:saveSetting("opdshelf_point", xp)
    UIManager:setDirty(self.dialog, "ui")
end

-- A point set by hand on any device, as the server sends it
function OPDShelf:adoptPoint(record)
    if type(record) ~= "table" or not record.manual or self.ui.document.info.has_pages then return end
    local ok, xp = pcall(self.locate, self, record)
    if ok then self:setPoint(xp) end
end

function OPDShelf:setMark(xp)
    self.mark = xp
    if xp then
        self.ui.doc_settings:saveSetting("opdshelf_mark", xp)
    else
        self.ui.doc_settings:delSetting("opdshelf_mark")
    end
end

-- Highlights the marked passage for a few seconds
function OPDShelf:showMark()
    local mark = self.pending_highlight
    self.pending_highlight = nil
    if not mark or self.closed then return end
    local doc = self.ui.document
    local last = mark.xp
    local wanted = math.max(#(mark.selected or ""), 1)
    for i = 1, 40 do -- luacheck: no unused
        local following = doc:getNextVisibleWordEnd(last)
        if not following then break end
        last = following
        if #(doc:getTextFromXPointers(mark.xp, last) or "") >= wanted then break end
    end
    if last == mark.xp then return end
    doc:getTextFromXPointers(mark.xp, last, true)
    UIManager:setDirty(self.dialog, "ui")
    self.clear_task = function()
        if self.closed then return end
        doc:clearSelection()
        UIManager:setDirty(self.dialog, "ui")
    end
    UIManager:scheduleIn(HIGHLIGHT_SECONDS, self.clear_task)
end

-- While Progress sync also syncs to this server, its page-top positions would
-- undo exact points: it sends the mark instead while it is on screen.
function OPDShelf:patchProgressSync()
    local kosync = self.ui.kosync
    if not kosync or not kosync.getLastProgress then return end
    local original = kosync.opdshelf_original or kosync.getLastProgress
    kosync.opdshelf_original = original
    kosync.getLastProgress = function(this)
        local mark = self.mark
        if mark and not self.ui.document.info.has_pages and self.ui.document:isXPointerInCurrentPage(mark) then
            return mark
        end
        return original(this)
    end
end

-- Progress sync syncing on its own at the same time only gets in the way
function OPDShelf:offerToStopProgressSync()
    local kosync = self.ui.kosync
    if not (kosync and kosync.settings and kosync.settings.auto_sync) then return end
    if self.state:readSetting("kosync_offer_done") then return end
    self.state:saveSetting("kosync_offer_done", true)
    self.state:flush()
    UIManager:show(ConfirmBox:new{
        text = _("OPDShelf now syncs reading positions by itself, live. Turn off automatic Progress sync so the two do not compete?"),
        ok_text = _("Turn off"),
        ok_callback = function()
            pcall(kosync.onKOSyncToggleAutoSync, kosync, false)
        end,
    })
end

-- ---------------------------------------------------------------------------
-- Live updates

function OPDShelf:liveEnabled()
    return self.state:readSetting("live") ~= false
end

function OPDShelf:startStream()
    if self.stream or self.closed or not self:hasBook() or not self:ready() or not self:liveEnabled() then return end
    if not NetworkMgr:isOnline() then return end
    UIManager:unschedule(self.retry_task)
    local reconnecting = self.stream_failures and self.stream_failures > 0
    self.stream = Stream.new{
        -- Who is listening, so the server's Devices page shows this one as connected now
        url = self.client.server .. "/api/progress/events?documents=" .. self.document
            .. "&device_id=" .. urlEncode(self.device_id or "") .. "&device=" .. urlEncode(self:deviceName()),
        headers = { ["Authorization"] = self.client:authorization(), ["User-Agent"] = "OPDShelf-KOReader" },
        on_open = function()
            self.stream_failures = 0
            -- Catch up with what changed while disconnected
            if reconnecting then
                self:pull("live")
                self:pullNotes()
            end
        end,
        on_event = function(name, data)
            self:onStreamEvent(name, data)
        end,
    }
    self.stream_task = self.stream_task or function() self:stepStream() end
    UIManager:scheduleIn(0.5, self.stream_task)
end

function OPDShelf:stepStream()
    local stream = self.stream
    if not stream then return end
    local alive, err, status = stream:step()
    if alive then
        UIManager:scheduleIn(STREAM_POLL, self.stream_task)
        return
    end
    self.stream = nil
    logger.dbg("OPDShelf: live connection ended:", err)
    if status == 401 or self.closed then return end
    self.stream_failures = (self.stream_failures or 0) + 1
    local wait = RETRY[math.min(self.stream_failures, #RETRY)]
    self.retry_task = self.retry_task or function() self:startStream() end
    UIManager:scheduleIn(wait, self.retry_task)
end

function OPDShelf:stopStream()
    if self.stream_task then UIManager:unschedule(self.stream_task) end
    if self.retry_task then UIManager:unschedule(self.retry_task) end
    if self.stream then
        self.stream:close()
        self.stream = nil
    end
    self.stream_failures = 0
end

function OPDShelf:onStreamEvent(name, data)
    if name == "hello" then
        local ok, body = pcall(JSON.decode, data)
        if ok then self:noteServerTime(body) end
    elseif name == "progress" then
        local ok, change = pcall(JSON.decode, data)
        if ok and type(change) == "table" and change.document == self.document then
            self:handleRemote(change.current, "live")
        end
    elseif name == "annotations" then
        local ok, change = pcall(JSON.decode, data)
        if ok and type(change) == "table" and change.document == self.document then
            self:receiveNotes(change.annotations, true)
        end
    elseif name == "marks" then
        local ok, change = pcall(JSON.decode, data)
        if ok and type(change) == "table" and change.document == self.document then
            self:applyMark(change.mark, change.cleared_at)
        end
    elseif name == "resync" then
        self:pull("live")
        self:pullNotes()
    end
end


-- ---------------------------------------------------------------------------
-- Finished books

--- Whether KOReader's own status of the open book is "Finished".
function OPDShelf:isComplete()
    local summary = self.ui.doc_settings:readSetting("summary")
    return type(summary) == "table" and summary.status == "complete"
end

--- Queues a mark when the book's "Finished" status changed since the last mark
-- this device sent or received. Finished sends "read"; no longer finished sends
-- "unread" if the book was read to the end, and clears the mark otherwise, so
-- the server shows how far it was read (the same as the other apps).
function OPDShelf:syncStatus()
    if not self:hasBook() or not self:ready() then return end
    local state = self:docState()
    local known_read = type(state.finish) == "table" and state.finish.state == "read"
    local complete = self:isComplete()
    if complete == known_read then return end
    local _progress, percentage = self:position()
    local item
    if complete then
        item = { state = "read", at = os.time() }
    elseif (percentage or 0) >= FINISHED_AT then
        item = { state = "unread", at = os.time() }
    else
        item = { at = os.time() }
    end
    local queue = self.state:readSetting("pending_marks") or {}
    queue[self.document] = item
    self.state:saveSetting("pending_marks", queue)
    self.state:flush()
    state.finish = { state = item.state or "clear", at = item.at }
    self:saveDocState()
    if NetworkMgr:isOnline() then self:flushMarks() end
end

--- Sends the queued marks. Only a rejection by OPDShelf itself (400 or 422 with
-- its JSON error) drops one; anything else (a proxy, a server being updated) is tried again.
function OPDShelf:flushMarks()
    local queue = self.state:readSetting("pending_marks") or {}
    if next(queue) == nil then return true end
    local ok = true
    for document, item in pairs(queue) do
        local code, body = self.client:putMark(document, item)
        if code == 200 and type(body) == "table" and type(body.marks) == "table" then
            queue[document] = nil
            self:noteServerTime(body)
            if document == self.document then
                self.state:saveSetting("pending_marks", queue)
                self:applyMark(body.marks[document])
            end
        elseif (code == 400 or code == 422) and type(body) == "table" and body.error then
            logger.warn("OPDShelf: mark rejected with", code)
            queue[document] = nil
        else
            ok = false
            break
        end
    end
    self.state:saveSetting("pending_marks", queue)
    self.state:flush()
    return ok
end

--- Applies the server's mark of the open book (`{ state, at }`), or the time it was
-- cleared, if it is newer than the last one this device knows and nothing of its own
-- is waiting to be sent: "read" finishes the book, anything else unfinishes it.
function OPDShelf:applyMark(mark, cleared_at)
    if not self:hasBook() then return end
    local incoming, at
    if type(mark) == "table" and type(mark.state) == "string" then
        incoming, at = mark.state, tonumber(mark.at) or 0
    elseif tonumber(cleared_at) then
        incoming, at = "clear", tonumber(cleared_at)
    else
        return
    end
    local queue = self.state:readSetting("pending_marks") or {}
    if queue[self.document] then return end
    local state = self:docState()
    if type(state.finish) == "table" and (tonumber(state.finish.at) or 0) >= at then return end
    state.finish = { state = incoming, at = at }
    self:saveDocState()
    local summary = self.ui.doc_settings:readSetting("summary")
    if type(summary) ~= "table" then summary = {} end
    if incoming == "read" and summary.status ~= "complete" then
        summary.status = "complete"
    elseif incoming ~= "read" and summary.status == "complete" then
        summary.status = "reading"
    else
        return
    end
    summary.modified = os.date("%Y-%m-%d")
    self.ui.doc_settings:saveSetting("summary", summary)
end

-- ---------------------------------------------------------------------------
-- Reader events

function OPDShelf:onReaderReady()
    if not self.ui.document then return end
    self.document = self:digest()
    if not self.document then return end
    self.mark = self.ui.doc_settings:readSetting("opdshelf_mark")
    self.point = self.ui.doc_settings:readSetting("opdshelf_point")
    if self.ui.view and self.ui.view.registerViewModule and not self.ui.document.info.has_pages then
        self.ui.view:registerViewModule("opdshelf_point", Point.new(self))
    end
    self.last_sent = self:position()
    -- Where the book opened: reading starts when the position leaves it
    self.seen_position = self.last_sent
    self:patchProgressSync()
    self.push_task = function() self:push() end
    self.started = true
    if not self:ready() then return end
    UIManager:scheduleIn(1, function()
        if self.closed then return end
        self:offerToStopProgressSync()
        if NetworkMgr:isOnline() then
            self:syncNow("open")
            self:pullNotes()
            self:startStream()
        end
    end)
end

function OPDShelf:onMoved()
    if not self.started or self.closed then return end
    local doc = self.ui.document
    if not doc.info.has_pages then
        if self.pending_highlight and doc:isXPointerInCurrentPage(self.pending_highlight.xp) then
            -- Wait for the page to be drawn
            UIManager:nextTick(function() self:showMark() end)
        elseif self.mark and not doc:isXPointerInCurrentPage(self.mark) then
            -- Reading went on: the page is the position again
            self:setMark(nil)
        end
    end
    local progress = self:position()
    -- Moving to a position from another device is not reading
    if self.following and (self:showing(self.following) or (self.following_at and os.time() - self.following_at < 2)) then
        self.following_at = nil
        self.seen_position = progress
        return
    end
    self.following = nil
    -- KOReader also says the page changed when nothing moved: on opening the
    -- book, laying it out again or drawing a dialog over it. Only a new
    -- position is reading; otherwise "read just now" would be shown, and sent.
    if progress == self.seen_position then return end
    self.seen_position = progress
    self.last_move = os.time()
    local state = self:docState()
    if not state.moved then
        state.moved = true
        self:saveDocState()
    end
    state.read_at = self.last_move
    if self.push_task then
        UIManager:unschedule(self.push_task)
        UIManager:scheduleIn(PUSH_DELAY, self.push_task)
    end
end

function OPDShelf:onPageUpdate()
    self:onMoved()
end

function OPDShelf:onPosUpdate()
    self:onMoved()
end

-- Sends a position not sent yet right away (closing, sleeping, losing the network)
function OPDShelf:pushNow()
    if not self:hasBook() then return end
    if self.push_task then UIManager:unschedule(self.push_task) end
    if self:docState().moved then
        self:push()
    end
end

function OPDShelf:onNetworkConnected()
    UIManager:scheduleIn(1, function()
        if self.closed then return end
        self:flush(false)
        if self:hasBook() then
            self:pull("open")
            self:pullNotes()
            self:startStream()
        end
        self:autoCheckForUpdate()
    end)
end

function OPDShelf:onNetworkDisconnecting()
    self:pushNow()
    self:stopStream()
end

function OPDShelf:onSuspend()
    self:syncStatus()
    self:pushNow()
    self:stopStream()
end

function OPDShelf:onResume()
    if not self:hasBook() then return end
    UIManager:scheduleIn(2, function()
        if self.closed or not NetworkMgr:isOnline() then return end
        self:syncNow("open")
        self:pullNotes()
        self:startStream()
    end)
end

function OPDShelf:onCloseDocument()
    self:syncStatus()
    self:pushNow()
    if self.notes_task then UIManager:unschedule(self.notes_task) end
    if self:hasBook() and NetworkMgr:isOnline() then self:pushNotes() end
    self.closed = true
    self:stopStream()
    self:closePrompt()
    if self.push_task then UIManager:unschedule(self.push_task) end
    if self.clear_task then UIManager:unschedule(self.clear_task) end
end

-- ---------------------------------------------------------------------------
-- Highlights and notes

function OPDShelf:notesEnabled()
    return self.state:readSetting("sync_notes") ~= false
        and self.ui.annotation ~= nil and type(self.ui.annotation.annotations) == "table"
end

function OPDShelf:notesSnapshot()
    if not self.notes_snapshot then
        self.notes_snapshot = self.ui.doc_settings:readSetting("opdshelf_notes") or {}
    end
    return self.notes_snapshot
end

function OPDShelf:saveNotesSnapshot()
    self.ui.doc_settings:saveSetting("opdshelf_notes", self.notes_snapshot)
end

-- Gives new highlights an id and notes when highlights changed here
function OPDShelf:trackNotes()
    if not self:notesEnabled() then return false end
    local changed = Notes.track(self.ui.annotation.annotations, self:notesSnapshot(), os.time(), function(item)
        return Notes.newId(self.device_id, item)
    end)
    if changed then self:saveNotesSnapshot() end
    return changed
end

function OPDShelf:notePercentage(item)
    local doc = self.ui.document
    if type(item.pos0) == "table" then
        local count = doc.getPageCount and doc:getPageCount() or 0
        return count > 0 and math.min(1, (item.pos0.page or 0) / count) or 0
    end
    return self:percentageAt(item.pos0)
end

function OPDShelf:notesExtra(item)
    return {
        percentage = item and self:notePercentage(item) or nil,
        device = self:deviceName(),
        device_id = self.device_id,
    }
end

-- KOReader says the highlights changed: they are sent a moment later
function OPDShelf:onAnnotationsModified()
    if self.applying_notes or not self.started or self.closed or not self:notesEnabled() then return end
    self:trackNotes()
    self.notes_task = self.notes_task or function() self:pushNotes() end
    UIManager:unschedule(self.notes_task)
    UIManager:scheduleIn(NOTES_DELAY, self.notes_task)
end

--- Sends highlights changed or deleted here.
function OPDShelf:pushNotes()
    if not self:hasBook() or not self:ready() or not self:notesEnabled() or not NetworkMgr:isOnline() then return end
    self:trackNotes()
    local snapshot = self:notesSnapshot()
    local out = Notes.outgoing(self.ui.annotation.annotations, snapshot, function(item) return self:notesExtra(item) end)
    if #out == 0 then return end
    local code, body = self.client:putAnnotations(self.document, {
        device = self:deviceName(), device_id = self.device_id, sent_at = os.time(), annotations = out,
    })
    if code ~= 200 or type(body) ~= "table" then
        logger.dbg("OPDShelf: highlights not sent:", code)
        self:noteError(T(_("Highlights not sent: %1"), code and ("HTTP " .. code) or tostring(body)))
        return
    end
    self:noteServerTime(body)
    Notes.agree(snapshot, out, body.annotations)
    self:saveNotesSnapshot()
    -- Changes made elsewhere meanwhile; and where the server kept another version of one sent
    -- (it compares with corrected clocks) that one is taken as it is, without comparing times here
    local rejected = {}
    for _, id in ipairs(type(body.rejected) == "table" and body.rejected or {}) do
        if type(id) == "string" then rejected[id] = true end
    end
    self:receiveNotes(body.annotations, false, rejected)
end

--- Gets the book's highlights from the server, then sends what changed here.
function OPDShelf:pullNotes()
    if not self:hasBook() or not self:ready() or not self:notesEnabled() or not NetworkMgr:isOnline() then return end
    local code, body = self.client:getAnnotations(self.document)
    if code ~= 200 or type(body) ~= "table" then return end
    self:receiveNotes(body.annotations, false)
    self:pushNotes()
end

-- Where a highlight from another device is in this book: its xpointers, or
-- else where its text is found
function OPDShelf:placeNote(item)
    local doc = self.ui.document
    local function squeeze(s) return ((s or ""):gsub("%s+", "")) end
    local want = squeeze(item.text)
    if self:validXPointer(item.pos0) and self:validXPointer(item.pos1) then
        local ok, got = pcall(doc.getTextFromXPointers, doc, item.pos0, item.pos1)
        got = ok and squeeze(got) or ""
        if want == "" or got == want or got:sub(1, 16) == want:sub(1, 16) then return true end
    end
    if want == "" or not doc.findAllText then return false end
    local text = util.cleanupSelectedText and util.cleanupSelectedText(item.text) or item.text
    local ok, found = pcall(doc.findAllText, doc, text:sub(1, 200), false, 0, 50, false)
    if not ok or type(found) ~= "table" or #found == 0 then return false end
    local hit = found[1]
    local near = self:percentageAt(item.pos0 or "")
    local best = math.huge
    for _, f in ipairs(found) do
        local d = math.abs(self:percentageAt(f.start) - near)
        if d < best then best, hit = d, f end
    end
    item.pos0, item.pos1, item.page = hit.start, hit["end"], hit.start
    return true
end

--- Applies highlights from the server: new ones, changed ones and deletions.
function OPDShelf:receiveNotes(list, live, force)
    if type(list) ~= "table" or not self:hasBook() or not self:notesEnabled() then return end
    local doc = self.ui.document
    self:trackNotes()
    local items = self.ui.annotation.annotations
    local snapshot = self:notesSnapshot()
    local actions = Notes.merge(items, list, snapshot, not live, force)
    if doc.info.has_pages then
        -- Highlights made in other readers are not drawn in a PDF or a comic, but the changes and
        -- deletions the server has of the ones made here are applied (or the next change made here
        -- would undo them everywhere)
        for _i, server in ipairs(actions.add) do snapshot[server.id] = nil end
        actions.add = {}
    end
    local count = #actions.add + #actions.update + #actions.remove
    if count == 0 then
        self:saveNotesSnapshot()
        return
    end
    self.applying_notes = true
    local added = 0
    for _, server in ipairs(actions.add) do
        local item = Notes.fromServer(server)
        if self:placeNote(item) then
            local datetime = item.datetime
            if doc.getPageFromXPointer then
                local ok, page = pcall(doc.getPageFromXPointer, doc, item.pos0)
                if ok then item.pageno = page end
            end
            if not item.chapter and self.ui.toc and self.ui.toc.getTocTitleByPage then
                local ok, title = pcall(self.ui.toc.getTocTitleByPage, self.ui.toc, item.pos0)
                if ok and title ~= "" then item.chapter = title end
            end
            local index
            if self.ui.annotation.addItem then
                index = self.ui.annotation:addItem(item)
            else
                table.insert(items, item)
                index = #items
            end
            item.datetime = datetime
            item.opdshelf_sig = Notes.signature(item)
            -- Placed by its text, so its xpointers are not the server's: what is agreed is this
            -- copy, or it would be sent again on every sync
            self:notesSnapshot()[server.id] = { sig = item.opdshelf_sig, updated = server.updated }
            added = added + 1
            self.ui:handleEvent(Event:new("AnnotationsModified", { item, nb_highlights_added = 1, index_modified = index }))
        else
            -- Its text is not in this copy of the book: remember that, so it is not searched for
            -- again on every sync (until the server's version of it changes)
            self:notesSnapshot()[server.id] = { sig = Notes.signature(server), updated = server.updated, missing = true }
        end
    end
    for _, pair in ipairs(actions.update) do
        local item, server = pair[1], pair[2]
        local had_note = item.note ~= nil and item.note ~= ""
        local fresh = Notes.fromServer(server)
        item.note, item.color, item.drawer = fresh.note, fresh.color, fresh.drawer
        item.opdshelf_kind = fresh.opdshelf_kind
        item.datetime_updated = fresh.datetime_updated
        item.opdshelf_updated = server.updated
        item.opdshelf_server = fresh.opdshelf_server
        item.opdshelf_sig = Notes.signature(item)
        self:notesSnapshot()[server.id] = { sig = item.opdshelf_sig, updated = server.updated }
        local has_note = item.note ~= nil
        self.ui:handleEvent(Event:new("AnnotationsModified", { item,
            nb_notes_added = (has_note and not had_note) and 1 or ((had_note and not has_note) and -1 or nil) }))
    end
    for _, item in ipairs(actions.remove) do
        for i = #items, 1, -1 do
            if items[i] == item then
                table.remove(items, i)
                self.ui:handleEvent(Event:new("AnnotationsModified", { item, nb_highlights_added = -1, index_modified = -i }))
                break
            end
        end
    end
    self.applying_notes = false
    self:saveNotesSnapshot()
    UIManager:setDirty(self.dialog, "ui")
    if live and added > 0 then
        Notification:notify(added == 1 and _("A highlight arrived from another device")
            or T(_("%1 highlights arrived from other devices"), added), Notification.SOURCE_ALWAYS_SHOW)
    end
end

-- ---------------------------------------------------------------------------
-- Library

function OPDShelf:downloadDir()
    local dir = self.state:readSetting("download_dir")
        or G_reader_settings:readSetting("download_dir")
        or G_reader_settings:readSetting("home_dir")
        or Device.home_dir
        or DataStorage:getDataDir()
    return (dir:gsub("/+$", ""))
end

function OPDShelf:chooseDownloadDir(done)
    local PathChooser = require("ui/widget/pathchooser")
    UIManager:show(PathChooser:new{
        select_directory = true,
        select_file = false,
        path = self:downloadDir(),
        onConfirm = function(path)
            self.state:saveSetting("download_dir", path)
            self.state:flush()
            if done then done() end
        end,
    })
end

--- Opens the library: where it was left, at `url` if given, or searching.
function OPDShelf:showLibrary(search, url, title)
    self:withAccount(function()
        if self.browser then
            if search then self.browser:search() end
            return
        end
        local Browser = require("opdshelf_browser")
        self.browser = Browser:new{ plugin = self }
        local session = self.library_session
        if url then
            self.browser:start(url, title)
            if session then self.browser.root = session.root end
        elseif session then
            self.browser:resume(session)
        else
            self.browser:start()
        end
        if search then self.browser:search() end
    end)
end

function OPDShelf:onOPDShelfLibrary()
    self:showLibrary()
    return true
end

function OPDShelf:showHome()
    if self.home then return end
    if self.ui.document then
        -- From a book: go to the file browser, as KOReader's own start screens do,
        -- and the plugin there shows the home screen
        home_requested = true
        self.ui:onHome()
        return
    end
    local kindle = (Device.isKindle and Device:isKindle()) or (Device.isEmulator and Device:isEmulator())
    local Home = require(kindle and "opdshelf_kindle" or "opdshelf_home")
    self.home = Home:new{ plugin = self }
    self.home:show()
end

function OPDShelf:onOPDShelfHome()
    self:showHome()
    return true
end

--- Whether the home screen opens at start and after closing a book (on unless turned off).
function OPDShelf:launcherEnabled()
    local start_with = G_reader_settings:readSetting("start_with") or "filemanager"
    if start_with == "opdshelf" then return true end
    -- On by default, unless KOReader was set to start with something else
    local on = self.state:readSetting("launcher")
    if on == nil then return start_with == "filemanager" end
    return on
end

function OPDShelf:setLauncher(on)
    self.state:saveSetting("launcher", on)
    self.state:flush()
    local start_with = G_reader_settings:readSetting("start_with")
    if on then
        G_reader_settings:saveSetting("start_with", "opdshelf")
    elseif start_with == "opdshelf" then
        G_reader_settings:saveSetting("start_with", "filemanager")
    end
end

-- Once per KOReader run: the file browser's home button opens the home screen,
-- and "Start with" lists it even if its menu is built elsewhere
function OPDShelf:patchFileManager()
    local ok, FileManager = pcall(require, "apps/filemanager/filemanager")
    if ok and type(FileManager) == "table" and FileManager.onHome and not FileManager._opdshelf_onHome then
        local original = FileManager.onHome
        FileManager._opdshelf_onHome = original
        FileManager.onHome = function(fm, ...)
            local plugin = rawget(fm, "opdshelf")
            if plugin and plugin.launcherEnabled and plugin:launcherEnabled() then
                plugin:showHome()
                return true
            end
            return original(fm, ...)
        end
    end
    local okm, FileManagerMenu = pcall(require, "apps/filemanager/filemanagermenu")
    if okm and type(FileManagerMenu) == "table" and FileManagerMenu.getStartWithMenuTable and not FileManagerMenu._opdshelf_start_with then
        local original = FileManagerMenu.getStartWithMenuTable
        FileManagerMenu._opdshelf_start_with = original
        FileManagerMenu.getStartWithMenuTable = function(...)
            local menu = original(...)
            OPDShelf.addStartWith(nil, { start_with = menu })
            return menu
        end
    end
end

-- Adds "OPDShelf home" to File browser → Settings → Start with
function OPDShelf:addStartWith(menu_items)
    local start_with = menu_items.start_with
    if not start_with or not start_with.sub_item_table or start_with.opdshelf then return end
    start_with.opdshelf = true
    table.insert(start_with.sub_item_table, {
        text = _("OPDShelf home"),
        checked_func = function() return G_reader_settings:readSetting("start_with") == "opdshelf" end,
        callback = function()
            G_reader_settings:saveSetting("start_with", "opdshelf")
            local plugin = OPDShelf.instance
            if plugin then plugin.state:saveSetting("launcher", true) plugin.state:flush() end
        end,
        radio = true,
    })
    -- Choosing another start screen turns the launcher off
    for _i, item in ipairs(start_with.sub_item_table) do
        local callback = item.callback
        if callback and item.text ~= _("OPDShelf home") then
            item.callback = function(...)
                local plugin = OPDShelf.instance
                if plugin then plugin.state:saveSetting("launcher", false) plugin.state:flush() end
                return callback(...)
            end
        end
    end
    local text_func = start_with.text_func
    start_with.text_func = function()
        if G_reader_settings:readSetting("start_with") == "opdshelf" then
            return T(_("Start with: %1"), _("OPDShelf home"))
        end
        return text_func and text_func() or start_with.text
    end
end

-- ---------------------------------------------------------------------------
-- Menu

function OPDShelf:showPositions()
    NetworkMgr:runWhenOnline(function()
        local code, body = self.client:getProgress(self.document)
        if code ~= 200 or type(body) ~= "table" then
            UIManager:show(InfoMessage:new{ text = _("Cannot reach the server."), timeout = 3 })
            return
        end
        self:noteServerTime(body)
        -- The latest position of each device
        local seen, buttons, dialog = {}, {}, nil
        for _i, record in ipairs(body.history or {}) do
            if not seen[record.device_id] and #buttons < 10 then
                seen[record.device_id] = true
                local label = self:describe(record)
                if record.device_id == self.device_id then label = T(_("%1 (this device)"), label) end
                if record.manual then label = label .. " ✎" end
                table.insert(buttons, { {
                    text = label,
                    align = "left",
                    callback = function()
                        UIManager:close(dialog)
                        self:goTo(record)
                    end,
                } })
            end
        end
        if #buttons == 0 then
            UIManager:show(InfoMessage:new{ text = _("No device has synced this book yet."), timeout = 3 })
            return
        end
        dialog = ButtonDialog:new{ title = _("Go to where a device left this book"), buttons = buttons }
        UIManager:show(dialog)
    end)
end

local function choiceMenu(self, key, default, choices)
    local items = {}
    for _i, choice in ipairs(choices) do
        table.insert(items, {
            text = choice[2],
            checked_func = function() return (self.state:readSetting(key) or default) == choice[1] end,
            radio = true,
            callback = function()
                self.state:saveSetting(key, choice[1])
                self.state:flush()
            end,
        })
    end
    return items
end

-- ---------------------------------------------------------------------------
-- Updates and status

-- Not called version(): KOReader's plugin loader copies every _meta.lua field
-- onto the plugin, and a release's _meta.lua has a version number.
function OPDShelf:installedVersion()
    return Update.localVersion(self:pluginDir())
end

--- Offer a newer plugin. Interactive checks also report errors and the up-to-date state.
-- Returns true after receiving a version, so a failed background check can be retried.
function OPDShelf:checkForUpdate(interactive)
    local function say(text)
        if interactive then UIManager:show(InfoMessage:new{ text = text, timeout = 4 }) end
    end
    local current = self:installedVersion()
    if not current then
        return say(_("This copy of the plugin does not update itself: it is not a release."))
    end
    if not self:ready() then
        return say(_("Set up the server first."))
    end
    local latest, err = Update.latest(self.client)
    if not latest then
        if interactive then self:noteError(T(_("Cannot look for updates: %1"), err)) end
        return say(T(_("Cannot look for updates: %1"), err))
    end
    if latest <= current then
        say(_("OPDShelf is up to date."))
        return true
    end
    local snoozed = tonumber(self.state:readSetting("update_snoozed_at"))
    if not interactive and snoozed and os.time() - snoozed >= 0 and os.time() - snoozed < UPDATE_SNOOZE then
        return true
    end
    UIManager:show(ConfirmBox:new{
        text = T(_("A new version of OPDShelf is available (%1). Update now?"), Update.describe(latest)),
        ok_text = _("Update"),
        cancel_text = _("Later"),
        ok_callback = function() self:installUpdate() end,
        cancel_callback = function()
            self.state:saveSetting("update_snoozed_at", os.time())
            self.state:flush()
        end,
    })
    return true
end

--- Check once per session from the active file browser, retrying on reconnection.
function OPDShelf:autoCheckForUpdate()
    if update_checked or OPDShelf.instance ~= self or self.ui.document or not NetworkMgr:isOnline() then return end
    local success, result = pcall(self.checkForUpdate, self, false)
    if not success then logger.warn("OPDShelf: update check failed:", result) end
    update_checked = success and result == true
end

function OPDShelf:installUpdate()
    local message = InfoMessage:new{ text = _("Downloading the update…") }
    UIManager:show(message)
    if UIManager.forceRePaint then UIManager:forceRePaint() end
    local ok, err = Update.install(self.client, self:pluginDir(), Update.koreaderFs())
    UIManager:close(message)
    if not ok then
        local text = T(_("The update failed: %1"), tostring(err))
        self:noteError(text)
        UIManager:show(InfoMessage:new{ text = text })
        return
    end
    local text = _("OPDShelf has been updated. Restart KOReader to use the new version.")
    if UIManager.askForRestart then
        UIManager:askForRestart(text)
    else
        UIManager:show(InfoMessage:new{ text = text })
    end
end

-- What the connection check says, in a few words
function OPDShelf:connectionState()
    if not self:ready() then return _("not set up") end
    if not NetworkMgr:isOnline() then return _("offline") end
    local code, body = self.client:json_request("GET", "/api/progress/0")
    if code == 200 or code == 400 then return _("connected") end
    if code == 401 then return _("wrong username or password") end
    if code then return T(_("the server answered %1"), code) end
    return T(_("cannot reach the server (%1)"), tostring(body))
end

function OPDShelf:showStatus()
    local version = self:installedVersion()
    local lines = {
        T(_("Version: %1"), version and Update.describe(version) or _("development copy")),
        T(_("Server: %1"), self.state:readSetting("server") or _("not set up")),
        T(_("Connection: %1"), self:connectionState()),
    }
    local positions = 0
    for _k in pairs(self.state:readSetting("pending") or {}) do positions = positions + 1 end
    lines[#lines+1] = T(_("Positions waiting to be sent: %1"), positions)
    if self:hasBook() and self:notesEnabled() then
        self:trackNotes()
        local out = Notes.outgoing(self.ui.annotation.annotations, self:notesSnapshot(), function() return {} end)
        lines[#lines+1] = T(_("Highlights of this book waiting to be sent: %1"), #out)
    end
    local err = self.state:readSetting("last_error")
    if type(err) == "table" and err.text then
        lines[#lines+1] = T(_("Last error: %1 (%2)"), err.text, os.date("%Y-%m-%d %H:%M", err.time or 0))
    else
        lines[#lines+1] = _("Last error: none")
    end
    local dialog
    dialog = ButtonDialog:new{
        title = table.concat(lines, "\n"),
        title_align = "left",
        buttons = { {
            { text = _("Check for updates"), callback = function()
                UIManager:close(dialog)
                NetworkMgr:runWhenOnline(function() self:checkForUpdate(true) end)
            end },
            { text = _("Close"), callback = function() UIManager:close(dialog) end },
        } },
    }
    UIManager:show(dialog)
end

function OPDShelf:addToMainMenu(menu_items)
    self:addStartWith(menu_items)
    menu_items.opdshelf = {
        text = _("OPDShelf"),
        sorting_hint = "tools",
        sub_item_table_func = function() return self:menuItems() end,
    }
end

-- Tools › OPDShelf: where to go, what to do with the book open, the
-- settings in one submenu, and the status. The home screen's menu shows
-- the same settings, from settingsItems().
function OPDShelf:menuItems()
    local in_book = self:hasBook()
    return {
        {
            text = _("OPDShelf home"),
            callback = function() self:showHome() end,
        },
        {
            text = _("Library"),
            callback = function() self:showLibrary() end,
        },
        {
            text = _("Search the library"),
            callback = function() self:showLibrary(true) end,
            separator = true,
        },
        {
            text = _("This book"),
            enabled_func = function() return in_book end,
            sub_item_table = self:bookItems(),
        },
        {
            text = _("Settings"),
            sub_item_table_func = function() return self:settingsItems() end,
            separator = true,
        },
        {
            text = _("Status and updates"),
            help_text = _("The plugin's version, the connection to the server, what is waiting to be sent and the last error."),
            callback = function() self:showStatus() end,
        },
    }
end

-- What can be done with the book open
function OPDShelf:bookItems()
    return {
        {
            text = _("Sync this book now"),
            callback = function() self:onOPDShelfSync() end,
        },
        {
            text = _("Go to where another device left it"),
            enabled_func = function() return self:ready() end,
            callback = function() self:showPositions() end,
        },
        {
            text = _("Go to the last position set"),
            enabled_func = function() return self:hasPoint() end,
            callback = function() self:onOPDShelfPoint() end,
        },
        {
            text = _("Highlights and notes"),
            help_text = _("The highlights and notes of this book, from every device. They sync with the web reader and the Android app."),
            callback = function() self.ui:handleEvent(Event:new("ShowBookmark")) end,
        },
    }
end

-- The settings, for Tools › OPDShelf › Settings and the home screen's menu.
-- `changed(what)` runs after the account ("account") or the download folder
-- ("folder") changed, for the home screen to load again.
function OPDShelf:settingsItems(changed)
    local function after(what, touchmenu_instance)
        return function()
            if touchmenu_instance then touchmenu_instance:updateItems() end
            if changed then changed(what) end
        end
    end
    return {
        {
            text_func = function()
                local server = self.state:readSetting("server")
                return server and T(_("Server: %1"), server) or _("Server and account")
            end,
            keep_menu_open = true,
            callback = function(touchmenu_instance)
                self:editAccount(after("account", touchmenu_instance))
            end,
        },
        {
            text_func = function() return T(_("Device name: %1"), self:deviceName()) end,
            keep_menu_open = true,
            callback = function(touchmenu_instance)
                local dialog
                dialog = InputDialog:new{
                    title = _("Name of this device on other devices"),
                    input = self:deviceName(),
                    buttons = { {
                        { text = _("Cancel"), id = "close", callback = function() UIManager:close(dialog) end },
                        { text = _("Save"), is_enter_default = true, callback = function()
                            local name = util.trim(dialog:getInputText() or "")
                            self.state:saveSetting("device_name", name ~= "" and name or nil)
                            self.state:flush()
                            UIManager:close(dialog)
                            if touchmenu_instance then touchmenu_instance:updateItems() end
                        end },
                    } },
                }
                UIManager:show(dialog)
                dialog:onShowKeyboard()
            end,
        },
        {
            text_func = function() return T(_("Download folder: %1"), self:downloadDir()) end,
            keep_menu_open = true,
            callback = function(touchmenu_instance)
                self:chooseDownloadDir(after("folder", touchmenu_instance))
            end,
        },
        {
            text = _("Show the home screen at start"),
            help_text = _("Opens OPDShelf's home screen instead of the file browser when KOReader starts and after closing a book, and the file browser's home button goes there."),
            checked_func = function() return self:launcherEnabled() end,
            callback = function() self:setLauncher(not self:launcherEnabled()) end,
            separator = true,
        },
        {
            text = _("Live sync while reading"),
            help_text = _("Keeps a connection to the server while a book is open, so reading done on other devices arrives at once. Positions are always sent after each page turn."),
            checked_func = function() return self:liveEnabled() end,
            callback = function()
                self.state:saveSetting("live", not self:liveEnabled())
                self.state:flush()
                if self:liveEnabled() then self:startStream() else self:stopStream() end
            end,
        },
        {
            text = _("Sync highlights and notes"),
            checked_func = function() return self.state:readSetting("sync_notes") ~= false end,
            callback = function()
                self.state:saveSetting("sync_notes", self.state:readSetting("sync_notes") == false)
                self.state:flush()
                if self:notesEnabled() then self:pullNotes() end
            end,
        },
        {
            text = _("When another device is further ahead"),
            sub_item_table = choiceMenu(self, "forward", "jump", {
                { "jump", _("Go there") },
                { "ask", _("Ask") },
                { "ignore", _("Stay here") },
            }),
        },
        {
            text = _("When another device is behind"),
            sub_item_table = choiceMenu(self, "backward", "ask", {
                { "ask", _("Ask") },
                { "jump", _("Go there") },
                { "ignore", _("Stay here") },
            }),
        },
    }
end

return OPDShelf
