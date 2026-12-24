--[[--
Kindle launcher. Uses the shared home screen for history, book actions,
local covers and KOReader events. The visible shelf is rebuilt on the UI
thread when its filter, page, screen size or available covers change.
@module opdshelf_kindle
--]]
local Blitbuffer = require("ffi/blitbuffer")
local BottomContainer = require("ui/widget/container/bottomcontainer")
local CenterContainer = require("ui/widget/container/centercontainer")
local Device = require("device")
local Event = require("ui/event")
local Font = require("ui/font")
local FrameContainer = require("ui/widget/container/framecontainer")
local Geom = require("ui/geometry")
local GestureRange = require("ui/gesturerange")
local HorizontalGroup = require("ui/widget/horizontalgroup")
local HorizontalSpan = require("ui/widget/horizontalspan")
local ImageWidget = require("ui/widget/imagewidget")
local InputContainer = require("ui/widget/container/inputcontainer")
local LeftContainer = require("ui/widget/container/leftcontainer")
local LineWidget = require("ui/widget/linewidget")
local NetworkMgr = require("ui/network/manager")
local OverlapGroup = require("ui/widget/overlapgroup")
local RightContainer = require("ui/widget/container/rightcontainer")
local TextBoxWidget = require("ui/widget/textboxwidget")
local TextWidget = require("ui/widget/textwidget")
local UIManager = require("ui/uimanager")
local VerticalGroup = require("ui/widget/verticalgroup")
local VerticalSpan = require("ui/widget/verticalspan")
local ConfirmBox = require("ui/widget/confirmbox")
local Trapper = require("ui/trapper")
local Browser = require("opdshelf_browser")
local Home = require("opdshelf_home")
local Catalog = require("opdshelf_catalog")
local Sync = require("opdshelf_sync")
local T = require("ffi/util").template
local _ = require("opdshelf_i18n")
local Screen = Device.screen
local Item = Browser.Item

local BLACK, WHITE = Blitbuffer.COLOR_BLACK, Blitbuffer.COLOR_WHITE
local GRAY, LIGHT = Blitbuffer.COLOR_GRAY_4 or Blitbuffer.COLOR_DARK_GRAY, Blitbuffer.COLOR_LIGHT_GRAY
local function pixels(size) return Screen:scaleBySize(size) end
local function face(size, bold) return Font:getFace(bold and "smallinfofontbold" or "smallinfofont", size) end
local function verticalSpace(height) return VerticalSpan:new({ width = height }) end
local function horizontalSpace(width) return HorizontalSpan:new({ width = width }) end
local function box(width, height) return Geom:new({ w = width, h = height }) end
local function rectangle(width, height, color)
    return LineWidget:new({ background = color or BLACK, dimen = box(width, height) })
end
local function at(widget, left, top)
    widget.overlap_offset = { left, top }
    return widget
end
local function text(value, size, options)
    options = options or {}
    return TextWidget:new({
        text = value,
        face = options.face or face(size, options.bold),
        fgcolor = options.color,
        max_width = options.w and math.max(1, options.w),
    })
end

local ICON = {
    power = "\u{F011}",
    moon = "\u{F186}",
    bulb = "\u{F0EB}",
    sync = "\u{F021}",
    history = "\u{F1DA}",
    wifi = "\u{F1EB}",
    folder = "\u{F07C}",
    bars = "\u{F0C9}",
    out = "\u{F08B}",
    cog = "\u{F013}",
    info = "\u{F05A}",
    star = "\u{F006}",
    search = "\u{F002}",
    rotate = "\u{F01E}",
    bed = "\u{F236}",
    grid = "\u{F009}",
    list = "\u{F03A}",
    box = "\u{F187}",
    down = "\u{F019}",
    tablet = "\u{F10A}",
    undo = "\u{F0E2}",
}

local KindleHome = Home:extend({ tab = "home", page = 1 })

local function percent(fraction) return T("%1 %", math.floor((fraction or 0) * 100 + 0.5)) end
local function duration(seconds)
    local minutes = math.floor((seconds or 0) / 60)
    if minutes < 60 then return T(_("%1 min"), minutes) end
    local hours = math.floor(minutes / 60)
    if minutes % 60 == 0 then return T(_("%1 h"), hours) end
    return T(_("%1 h %2 min"), hours, minutes % 60)
end

--- Initialize the shelf with local history before making any network requests.
function KindleHome:init()
    Home.init(self)
    self.view = self.plugin.state:readSetting("shelf_views") or {}
    self.home_filter, self.library_filter = "reading", "all"
    self:restoreCatalog()
end

function KindleHome:restoreCatalog()
    self.catalog_client = self.plugin.client
    local saved, reason = Catalog.read(self.catalog_client)
    if reason == "account changed" then
        self.remote_started, self.recent = {}, {}
        self.browser.remote = self.remote_started
        if self.history[1] then self.history[1].remote = nil end
    end
    self.library, self.by_document = Catalog.entries(self.catalog_client.server, saved or {})
    self.loaded = saved ~= nil
end

--- Request the chart only when opening or refreshing the statistics tab.
function KindleHome:loadReport()
    local code, report = self.plugin.client:json_request("GET", "/api/stats?range=30d")
    if
        code ~= 200
        or type(report) ~= "table"
        or type(report.today) ~= "table"
        or type(report.streak) ~= "table"
        or type(report.days) ~= "table"
        or #report.days == 0
    then
        return
    end
    for _, day in ipairs(report.days) do
        if type(day) ~= "table" or type(day.seconds) ~= "number" or type(day.date) ~= "string" then return end
    end
    self.report = report
end

--- Refresh the account's catalog and progress, falling back to the OPDS feed on older servers.
function KindleHome:loadRemote()
    if self.closed then return end
    local client = self.plugin.client
    if self.catalog_client ~= client then
        self:restoreCatalog()
        self.drill, self.report = nil, nil
        self:refresh()
    end
    if not self.plugin:ready() or not NetworkMgr:isOnline() then return Home.loadRemote(self) end
    local books, code = Catalog.fetch(client)
    if not books then
        self.unavailable = true
        if code == 404 then return Home.loadRemote(self) end
        self.connected = false
        self.server_error = code == 401
                and _("The server did not accept the username or password. Tap here to check them.")
            or nil
        return self:refresh()
    end
    self.loaded, self.connected, self.offline = true, true, false
    self.unavailable, self.server_error = nil, nil
    self.library, self.by_document = Catalog.entries(client.server, books)
    if self.plugin.flush then self.plugin:flush(false) end
    local status, progress = client:getLibraryProgress()
    if status == 200 and type(progress) == "table" and type(progress.books) == "table" then
        self.plugin:noteServerTime(progress)
        self.remote_started = Home.remoteStarted(progress, nil, self.plugin.server_offset, client.server)
        self.browser.remote = self.remote_started
        if self.history[1] then self.history[1].remote = nil end
        self:noteFurther(progress)
        self:keep()
    end
    if self.tab == "stats" then self:loadReport() end
    self:refresh()
end

function KindleHome:books(articles)
    local matches = {}
    for _, entry in ipairs(self.library) do
        if entry.article == (articles == true) then matches[#matches + 1] = entry end
    end
    return matches
end

function KindleHome:groups(key) return Catalog.groups(self:books(), key) end

function KindleHome:onlyHere()
    local known, result = self.by_document, {}
    for _, record in ipairs(self.browser:bookIndex().here) do
        if not record.entry and not record.lib_path and not known[record.document or ""] then
            result[#result + 1] = { record = record, title = record.title, authors = record.authors }
        end
    end
    return result
end

function KindleHome:missing(entries)
    local result, bytes = {}, 0
    for _, entry in ipairs(entries) do
        if not entry.record and not self.browser:onDevice(entry) then
            result[#result + 1] = entry
            bytes = bytes + (tonumber(entry.acquisitions[1].length) or 0)
        end
    end
    return result, bytes
end

function KindleHome:downloadNext(entries, index)
    if self.closed or not entries[index] then return end
    local entry = entries[index]
    local path, present, acquisition = self.browser:localFile(entry)
    local function advance() self:downloadNext(entries, index + 1) end
    if present then return UIManager:nextTick(advance) end
    if not path or not acquisition then return end
    Trapper:wrap(function() self.browser:fetchBook(entry, acquisition, path, advance) end)
end

--- Confirm the total size once. A failed or cancelled download stops the queue.
function KindleHome:downloadAll(entries)
    local list, bytes = self:missing(entries)
    if #list == 0 then return end
    local function start() self:downloadNext(list, 1) end
    UIManager:show(ConfirmBox:new({
        text = T(_("Download %1 books (%2)?"), #list, Browser.formatSize(bytes) or "?"),
        ok_text = _("Download"),
        ok_callback = function() NetworkMgr:runWhenOnline(start) end,
    }))
end

--- List the active shelf, or the contents of the group opened from it.
function KindleHome:items()
    if self.drill then return self.drill.entries end
    local filter = self.tab == "home" and self.home_filter or self.library_filter
    if self.tab == "folders" then return self:groups("folder") end
    if filter == "reading" then
        local result = {}
        for _, record in ipairs(self:startedBooks()) do
            record.entry = self.by_document[record.document] or record.entry
            result[#result + 1] =
                { record = record, entry = record.entry, title = record.title, authors = record.authors }
        end
        return result
    elseif filter == "new" then
        local result = self:books()
        table.sort(result, function(first, second) return first.modified > second.modified end)
        return result
    elseif filter == "articles" then
        return self:books(true)
    elseif filter == "series" then
        return self:groups("series")
    elseif filter == "authors" then
        return self:groups("authors")
    elseif filter == "here" then
        local result = {}
        for _, entry in ipairs(self:books()) do
            if self.browser:onDevice(entry) then result[#result + 1] = entry end
        end
        for _, item in ipairs(self:onlyHere()) do
            result[#result + 1] = item
        end
        table.sort(result, Catalog.byTitle)
        return result
    elseif filter == "missing" then
        local result = self:missing(self:books())
        table.sort(result, Catalog.byTitle)
        return result
    end
    local result = self:books()
    for _, item in ipairs(self:onlyHere()) do
        result[#result + 1] = item
    end
    table.sort(result, Catalog.byTitle)
    return result
end

--- Combine progress, download state and cover availability for a visible book.
function KindleHome:bookStatus(item)
    local entry, record = item.entry or item, item.record
    record = record or self.browser:bookFor(entry)
    local current = self.history[1]
    if current and current.document and current.document == (entry.document or record and record.document) then
        record = current
    end
    local here = record and (record.on_device or record == current) or self.browser:onDevice(entry)
    local cover = record and record.on_device and record.path and self:localCover(record)
    if not cover and entry.thumbnail then
        cover = self.browser:cachedCover(entry)
        if not cover then self.shown_entries[#self.shown_entries + 1] = entry end
    end
    return {
        percent = record and record.percent or 0,
        finished = record and record.finished,
        device = record and record.device,
        time = record and record.time,
        here = here,
        cover = cover,
    }
end

function KindleHome:open(item)
    if item.group then
        self.drill, self.page, self.back_page = item, 1, self.page
        return self:refresh()
    end
    if item.record then return self:openRecord(item.record) end
    self.browser:showDetails(item)
end

function KindleHome:hold(item)
    if item.group then return end
    if item.record then return self:recordActions(item.record) end
    return self.browser:bookActions(item)
end

--- Fit a cached image, or a title placeholder, inside the cover frame.
local function coverBox(title, cover, width, height, shadow, behind)
    shadow = shadow or pixels(2)
    local cell_width, cell_height = width - shadow, height - shadow
    local inner
    if type(cover) == "table" and cover.bb then
        inner = ImageWidget:new({
            image = cover.bb,
            image_disposable = false,
            width = cell_width - 2,
            height = cell_height - 2,
        })
    elseif type(cover) == "string" then
        inner = ImageWidget:new({
            file = cover,
            width = cell_width - 2,
            height = cell_height - 2,
            file_do_cache = false,
        })
    elseif behind then
        inner = horizontalSpace(1)
    else
        inner = TextBoxWidget:new({
            text = title,
            bgcolor = Blitbuffer.COLOR_GRAY_E,
            face = Font:getFace("tfont", math.max(9, math.floor(width / pixels(9)))),
            bold = true,
            width = math.floor(cell_width * 0.82),
            alignment = "center",
            height = math.floor(cell_height * 0.8),
            height_adjust = true,
            height_overflow_show_ellipsis = true,
        })
    end
    return OverlapGroup:new({
        dimen = box(width, height),
        at(rectangle(cell_width, cell_height, Blitbuffer.COLOR_GRAY_9 or LIGHT), shadow, shadow),
        FrameContainer:new({
            width = cell_width,
            height = cell_height,
            bordersize = 1,
            padding = 0,
            margin = 0,
            background = Blitbuffer.COLOR_GRAY_E,
            CenterContainer:new({ dimen = box(cell_width - 2, cell_height - 2), inner }),
        }),
    })
end

local function progress(width, height, fraction, mark)
    local group_widget = OverlapGroup:new({ dimen = box(width, height), rectangle(width, height, LIGHT) })
    if fraction > 0 then
        table.insert(group_widget, rectangle(math.max(height, math.floor(width * math.min(1, fraction))), height))
    end
    if mark then
        table.insert(group_widget, at(rectangle(math.max(2, pixels(2)), height), math.floor(width * mark), 0))
    end
    return group_widget
end

function KindleHome:status(size)
    self.clock_widget = text(self:clockText(), size)
    self.status_bar = self.clock_widget
    local group = HorizontalGroup:new({ align = "center" })
    local wifi = false
    pcall(function() wifi = NetworkMgr:isWifiOn() end)
    if wifi then
        table.insert(group, text(ICON.wifi, size - 2))
        table.insert(group, horizontalSpace(pixels(8)))
    end
    pcall(function() table.insert(group, text(T("%1 %", Device:getPowerDevice():getCapacity()), size)) end)
    return self.clock_widget, group
end

--- Continue the latest local book, with the most recent remote progress alongside.
function KindleHome:hero(width)
    local book = self.history[1]
    if not book then
        local height = math.min(pixels(120), math.floor(self.dimen.h / 4))
        return Item:new({
            width = width,
            height = height,
            callback = function()
                self.plugin:withAccount(function()
                    self:go("library")
                    self:loadRemote()
                end)
            end,
            CenterContainer:new({
                dimen = box(width, height),
                VerticalGroup:new({
                    align = "center",
                    text(_("Nothing read yet"), 20, { bold = true }),
                    verticalSpace(pixels(6)),
                    text(_("Choose a book from your library to get started"), 15, { color = GRAY }),
                }),
            }),
        })
    end
    book.entry = self.by_document[book.document]
    local cover_width = math.floor(math.min(self.dimen.w, self.dimen.h * 0.75) * 0.255)
    local cover_height = math.floor(cover_width * 1.5)
    local gap = pixels(14)
    local text_width = width - cover_width - gap
    local clock, right = self:status(14)
    local status = OverlapGroup:new({
        dimen = box(text_width, pixels(20)),
        LeftContainer:new({ dimen = box(text_width, pixels(20)), clock }),
        RightContainer:new({ dimen = box(text_width, pixels(20)), right }),
    })
    local title_face = Font:getFace("tfont", 23)
    local sample =
        TextBoxWidget:new({ text = "A\nA", face = title_face, bold = true, width = text_width, line_height = 0.1 })
    local title_height = sample:getSize().h
    sample:free()
    local title = TextBoxWidget:new({
        text = book.title,
        face = title_face,
        bold = true,
        width = text_width,
        line_height = 0.1,
        height = title_height,
        height_adjust = true,
        height_overflow_show_ellipsis = true,
    })
    local entry = book.entry
    local author = text(
        table.concat(#(book.authors or {}) > 0 and book.authors or entry and entry.authors or {}, ", "),
        16,
        { color = GRAY, w = text_width }
    )
    local remote = book.remote
    local left_label = text(percent(book.percent), 15, { bold = true })
    local note = remote
            and T(
                "%1: %2",
                type(remote.device) == "string" and remote.device or _("Other device"),
                percent(tonumber(remote.percentage))
            )
        or book.time and Sync.ago(book.time, os.time(), _, T)
        or ""
    local foot = VerticalGroup:new({
        align = "left",
        progress(text_width, pixels(6), book.percent or 0, remote and tonumber(remote.percentage)),
        verticalSpace(pixels(5)),
        OverlapGroup:new({
            dimen = box(text_width, pixels(20)),
            LeftContainer:new({ dimen = box(text_width, pixels(20)), left_label }),
            RightContainer:new({
                dimen = box(text_width, pixels(20)),
                text(note, 14, { color = not remote and GRAY or nil, w = text_width * 0.75 }),
            }),
        }),
    })
    local top = VerticalGroup:new({
        align = "left",
        status,
        verticalSpace(pixels(4)),
        rectangle(text_width, 1, GRAY),
        verticalSpace(pixels(8)),
        title,
        verticalSpace(pixels(2)),
        author,
        verticalSpace(pixels(8)),
    })
    local room = cover_height - top:getSize().h - foot:getSize().h - pixels(8)
    top:resetLayout()
    if entry and entry.summary and room > pixels(20) then
        table.insert(
            top,
            TextBoxWidget:new({
                text = entry.summary,
                face = face(14),
                width = text_width,
                height = room,
                height_adjust = true,
                height_overflow_show_ellipsis = true,
            })
        )
    end
    self.shown_local[1] = book

    local cover
    if entry and entry.image then
        entry.big = entry.big or { thumbnail = entry.image }
        local big = entry.big
        cover = self.browser:cachedCover(big)
        if not cover then self.shown_entries[#self.shown_entries + 1] = big end
    end
    cover = cover or self:localCover(book) or (entry and self.browser:cachedCover(entry))
    return Item:new({
        width = width,
        height = cover_height,
        callback = function() self:openBook(book.path) end,
        hold_callback = function() self:localActions(book) end,
        HorizontalGroup:new({
            align = "top",
            coverBox(book.title, cover, cover_width, cover_height, pixels(3)),
            horizontalSpace(gap),
            OverlapGroup:new({
                dimen = box(text_width, cover_height),
                top,
                BottomContainer:new({ dimen = box(text_width, cover_height), foot }),
            }),
        }),
    })
end

function KindleHome:strip(width, choices, current, set)
    local height = pixels(34)
    local tools = {}
    if self.tab == "library" then tools[1] = { ICON.search, function() self:openLibrary(true) end } end
    local grid = self:isGrid()
    tools[#tools + 1] = { grid and ICON.list or ICON.grid, function() self:toggleView() end }
    local tool_width = pixels(40)
    local room = width - #tools * tool_width - 2
    local row = HorizontalGroup:new({ align = "center" })
    local natural, total_width = {}, 0
    for index, choice in ipairs(choices) do
        local label = text(choice[2], 14, { bold = true })
        natural[index] = label:getSize().w
        total_width = total_width + natural[index]
        label:free()
    end
    for index, choice in ipairs(choices) do
        local cell = math.floor(room * natural[index] / math.max(total_width, 1))
        if total_width <= room then cell = math.floor(natural[index] + (room - total_width) / #choices) end
        local active = choice[1] == current
        table.insert(
            row,
            Item:new({
                width = cell,
                height = height - 2,
                callback = function()
                    self.page = 1
                    set(choice[1])
                    self:refresh()
                end,
                FrameContainer:new({
                    width = cell,
                    height = height - 2,
                    bordersize = 0,
                    padding = 0,
                    margin = 0,
                    background = active and BLACK or WHITE,
                    CenterContainer:new({
                        dimen = box(cell, height - 2),
                        text(
                            choice[2],
                            14,
                            { bold = active, color = active and WHITE or BLACK, w = cell - pixels(6) }
                        ),
                    }),
                }),
            })
        )
    end
    for _, label in ipairs(tools) do
        table.insert(row, rectangle(1, height - 2, BLACK))
        table.insert(
            row,
            Item:new({
                width = tool_width - 1,
                height = height - 2,
                callback = label[2],
                CenterContainer:new({ dimen = box(tool_width - 1, height - 2), text(label[1], 15) }),
            })
        )
    end
    return FrameContainer:new({
        width = width,
        height = height,
        bordersize = 1,
        padding = 0,
        margin = 0,
        LeftContainer:new({ dimen = box(width - 2, height - 2), row }),
    })
end

--- Remember list or grid independently on each tab.
function KindleHome:toggleView()
    self.view[self.tab] = self:isGrid() and "list" or "grid"
    self.plugin.state:saveSetting("shelf_views", self.view)
    self.plugin.state:flush()
    self.page = 1
    self:refresh()
end

function KindleHome:isGrid() return (self.view[self.tab] or "grid") == "grid" end

function KindleHome:heading(width, title, back)
    local height = pixels(40)
    local clock, right = self:status(14)
    table.insert(right, 1, horizontalSpace(pixels(10)))
    table.insert(right, 1, clock)
    local label = HorizontalGroup:new({ align = "center" })
    if back then
        table.insert(label, text("‹", 26))
        table.insert(label, horizontalSpace(pixels(10)))
    end
    table.insert(
        label,
        TextWidget:new({
            text = title,
            face = Font:getFace("tfont", 23),
            bold = true,
            max_width = math.floor(width * 0.68),
        })
    )
    local label_width = math.floor(width * 0.72)
    local left = LeftContainer:new({ dimen = box(label_width, height), label })
    return OverlapGroup:new({
        dimen = box(width, height),
        back and Item:new({ width = label_width, height = height, callback = back, left }) or left,
        RightContainer:new({ dimen = box(width, height), right }),
    })
end

local function noteFor(status)
    if status.finished then return _("Completed") end
    if status.percent > 0 then
        return percent(status.percent) .. (status.device and not status.here and " · " .. status.device or "")
    end
    return nil
end

local function caption(title, second, width, height)
    local one = text(title, 13, { bold = true })
    if one:getSize().w <= width then
        return VerticalGroup:new({ align = "center", one, text(second, 12, { color = GRAY, w = width }) })
    end
    one:free()
    return TextBoxWidget:new({
        text = title,
        face = face(13, true),
        width = width,
        height = height,
        line_height = 0.05,
        alignment = "center",
        height_adjust = true,
        height_overflow_show_ellipsis = true,
    })
end

--- Start each series near its first unread volume.
function KindleHome:seriesRow(group, width, height)
    local read, first = 0, nil
    for index, entry in ipairs(group.entries) do
        local record = self.browser:bookFor(entry)
        if record and record.finished then
            read = read + 1
        elseif not first then
            first = index
        end
    end
    local count, columns = #group.entries, 4
    first = math.max(1, math.min((first or 1) - 1, count - columns + 1))
    local heading_height = pixels(30)
    local head = OverlapGroup:new({
        dimen = box(width, heading_height),
        LeftContainer:new({
            dimen = box(width, heading_height),
            text(group.title, 17, { bold = true, w = width * 0.65 }),
        }),
        RightContainer:new({
            dimen = box(width, heading_height),
            text(T(_("%1 of %2 read  ›"), read, count), 13, { color = GRAY }),
        }),
    })
    local cell_height = height - heading_height - pixels(6)
    local cell_width =
        math.min(math.floor((width - 3 * pixels(12)) / columns), math.floor((cell_height - pixels(43)) / 1.5))
    local gaps = Home.gaps(width, columns, cell_width)
    local row = HorizontalGroup:new({ align = "top" })
    for choice = 1, math.min(columns, count) do
        if choice > 1 then table.insert(row, horizontalSpace(gaps[choice - 1])) end
        table.insert(row, self:gridCell(group.entries[first + choice - 1], cell_width, cell_height))
    end
    return VerticalGroup:new({
        align = "left",
        Item:new({ width = width, height = heading_height, callback = function() self:open(group) end, head }),
        verticalSpace(pixels(6)),
        row,
    })
end

function KindleHome:gridCell(item, width, height)
    local entry, status = item.entry or item, self:bookStatus(item)
    local caption_height = pixels(38)
    local cell_height = height - caption_height - pixels(5)
    local cell_width = math.min(width, math.floor(cell_height / 1.5))
    cell_height = math.floor(cell_width * 1.5)
    local cover = coverBox(item.title, status.cover, cell_width, cell_height)
    if status.percent > 0 and not status.finished then
        local bar_width = cell_width - pixels(2)
        table.insert(cover, at(rectangle(bar_width, pixels(7), WHITE), 0, cell_height - pixels(2) - pixels(7)))
        table.insert(
            cover,
            at(progress(bar_width - 2, pixels(5), status.percent), 1, cell_height - pixels(2) - pixels(6))
        )
    end
    local distance, left = pixels(22), cell_width - pixels(2)
    local function mark(sign, dark)
        left = left - distance
        table.insert(
            cover,
            at(
                FrameContainer:new({
                    width = distance,
                    height = distance,
                    padding = 0,
                    margin = 0,
                    bordersize = 1,
                    background = dark and BLACK or WHITE,
                    CenterContainer:new({
                        dimen = box(distance - 2, distance - 2),
                        text(sign, 13, { bold = true, color = dark and WHITE or BLACK }),
                    }),
                }),
                left,
                0
            )
        )
    end
    if status.finished then mark("✓", true) end
    if not status.here then mark(ICON.down) end
    local second = noteFor(status) or table.concat(entry.authors or {}, ", ")
    return Item:new({
        width = width,
        height = height,
        callback = function() self:open(item) end,
        hold_callback = function() self:hold(item) end,
        OverlapGroup:new({
            dimen = box(width, height),
            VerticalGroup:new({
                align = "center",
                horizontalSpace(width),
                cover,
                verticalSpace(pixels(5)),
                caption(item.title, second, width, caption_height),
            }),
        }),
    })
end

function KindleHome:listRow(item, width, height)
    local padding = pixels(6)
    local cell_height = height - 2 * padding - 1
    local cell_width = math.floor(cell_height / 1.5)
    local text_width = width - cell_width - pixels(12)
    local entry = item.entry or item
    local column = VerticalGroup:new({ align = "left" })
    local cover
    if item.group then
        cover = self:stack(item, cell_width, cell_height, true)
        table.insert(column, text(item.title, 17, { bold = true, w = text_width }))
        table.insert(column, verticalSpace(pixels(3)))
        table.insert(column, text(T(_("%1 books"), #item.entries), 14, { color = GRAY }))
    else
        local status = self:bookStatus(item)
        cover = coverBox(item.title, status.cover, cell_width, cell_height)
        table.insert(column, text(item.title, 16, { bold = true, w = text_width }))
        local authors = table.concat(entry.authors or {}, ", ")
        if entry.series and entry.series_index then
            authors = authors .. " · " .. entry.series .. " " .. entry.series_index
        end
        table.insert(column, text(authors, 13, { color = GRAY, w = text_width }))
        if entry.summary then
            table.insert(column, verticalSpace(pixels(3)))
            table.insert(column, text(entry.summary, 13, { w = text_width }))
        end
        local note = noteFor(status)
        if not status.here and note then note = note .. " · " .. _("Not downloaded") end
        note = note or (status.here and _("Downloaded") or _("Not downloaded"))
        table.insert(column, verticalSpace(pixels(6)))
        local label = text(note, 13, { w = text_width * 0.5 })
        local bar_width = math.floor(text_width * 0.5)
        table.insert(
            column,
            status.percent > 0
                    and HorizontalGroup:new({
                        align = "center",
                        progress(bar_width, pixels(5), status.finished and 1 or status.percent),
                        horizontalSpace(pixels(10)),
                        label,
                    })
                or label
        )
    end
    return Item:new({
        width = width,
        height = height,
        callback = function() self:open(item) end,
        hold_callback = function() self:hold(item) end,
        VerticalGroup:new({
            align = "left",
            LeftContainer:new({
                dimen = box(width, height - 1),
                HorizontalGroup:new({ align = "center", cover, horizontalSpace(pixels(12)), column }),
            }),
            rectangle(width, 1, LIGHT),
        }),
    })
end

function KindleHome:stack(group, width, height, single)
    local covers = {}
    for index = 1, math.min(single and 1 or 3, #group.entries) do
        local entry = group.entries[index]
        covers[index] = { entry, self:bookStatus(entry).cover }
    end
    if single then return coverBox(covers[1][1].title, covers[1][2], width, height) end
    local front_width = math.floor(width * 0.56)
    local front_height = math.min(height, math.floor(front_width * 1.5))
    front_width = math.floor(front_height / 1.5)
    local group_widget = OverlapGroup:new({ dimen = box(width, front_height) })
    local step = math.floor((width - front_width) / 2)
    for index = #covers, 1, -1 do
        local value = 1 - (index - 1) * 0.1
        local cell_height = math.floor(front_height * value)
        local cell_width = math.floor(cell_height / 1.5)
        local left = index == 1 and 0 or math.min(width - cell_width, front_width + (index - 1) * step - cell_width)
        table.insert(
            group_widget,
            at(
                coverBox(covers[index][1].title, covers[index][2], cell_width, cell_height, nil, index > 1),
                left,
                front_height - cell_height
            )
        )
    end
    return group_widget
end

function KindleHome:groupCell(group, width, height)
    local stack = self:stack(group, width, height - pixels(46))
    local count = #group.entries
    return Item:new({
        width = width,
        height = height,
        callback = function() self:open(group) end,
        OverlapGroup:new({
            dimen = box(width, height),
            VerticalGroup:new({
                align = "left",
                stack,
                verticalSpace(pixels(5)),
                text(group.title, 16, { bold = true, w = width }),
                text(count == 1 and _("1 book") or T(_("%1 books"), count), 13, { color = GRAY }),
            }),
        }),
    })
end

local function shelfCell(home, item, width, height, shelves, columns)
    if shelves then return home:seriesRow(item, width, height) end
    if columns == 1 then return home:listRow(item, width, height) end
    if item.group then return home:groupCell(item, width, height) end
    return home:gridCell(item, width, height)
end

--- Lay out the visible page of covers, series, folders or list rows.
function KindleHome:content(width, height)
    local items = self:items()
    local pager_height = pixels(30)
    local body_height = height - pager_height
    local group_widget = VerticalGroup:new({ align = "left" })
    if #items == 0 then
        self.page, self.pages = 1, 1
        local message = self:problem()
        local action
        if not self.plugin:ready() or self.server_error then
            action = function()
                self.plugin:editAccount(function() self:loadRemote() end)
            end
        elseif self.unavailable and not self.loaded then
            message = _("Open the library")
            action = function() self:openLibrary() end
        end
        message = message or (self.loaded and _("Nothing here yet") or _("Loading library…"))
        local label = TextBoxWidget:new({
            text = message,
            face = face(16),
            width = width,
            alignment = "center",
            fgcolor = GRAY,
        })
        local center = CenterContainer:new({ dimen = box(width, height), label })
        if action then return Item:new({ width = width, height = height, callback = action, center }) end
        return center
    end
    local groups = items[1].group
    local gap = pixels(12)
    local shelves = groups and self.tab == "home" and self:isGrid()
    local columns, rows
    if shelves then
        columns, rows = 1, math.max(1, math.min(math.floor(body_height / pixels(190)), #items))
    elseif self:isGrid() then
        if groups then
            rows = math.max(1, math.floor(body_height / pixels(165)))
            columns = width > pixels(700) and 3 or 2
        else
            rows = math.max(1, math.floor(body_height / pixels(165)))
            columns = math.max(4, math.floor(width / pixels(135)))
        end
    else
        columns, rows = 1, math.max(1, math.floor(body_height / pixels(106)))
    end
    local page_size = columns * rows
    local pages = math.max(1, math.ceil(#items / page_size))
    self.pages = pages
    self.page = math.max(1, math.min(self.page, pages))
    local row_gap = (groups and columns > 1 and pixels(20)) or (columns > 1 or shelves) and pixels(12) or 0
    local cell_height = math.floor((body_height - (rows - 1) * row_gap) / rows)
    if groups and columns > 1 then gap = pixels(22) end
    local widths = Home.split(width, columns, gap)
    local gaps = {}
    if columns > 1 and not groups then
        local cell_width = math.min(widths[columns], math.floor((cell_height - pixels(43)) / 1.5))
        for choice = 1, columns do
            widths[choice] = cell_width
        end
        gaps = Home.gaps(width, columns, cell_width)
    end
    local index = (self.page - 1) * page_size + 1
    for record = 1, rows do
        local row = HorizontalGroup:new({ align = "top" })
        for choice = 1, columns do
            local item = items[index]
            if item then
                table.insert(row, horizontalSpace(choice == 1 and 0 or gaps[choice - 1] or gap))
                table.insert(row, shelfCell(self, item, widths[choice], cell_height, shelves, columns))
            end
            index = index + 1
        end
        if record > 1 and row_gap > 0 then table.insert(group_widget, verticalSpace(row_gap)) end
        table.insert(group_widget, row)
    end
    local page =
        VerticalGroup:new({ align = "left", OverlapGroup:new({ dimen = box(width, body_height), group_widget }) })
    if pages > 1 then
        local bar_width = pixels(70)
        local function arrow(value, distance, active)
            return Item:new({
                width = bar_width,
                height = pager_height,
                callback = function() self:turn(distance) end,
                CenterContainer:new({
                    dimen = box(bar_width, pager_height),
                    text(value, 20, { color = not active and LIGHT or nil }),
                }),
            })
        end
        table.insert(
            page,
            CenterContainer:new({
                dimen = box(width, pager_height),
                HorizontalGroup:new({
                    align = "center",
                    arrow("‹", -1, self.page > 1),
                    text(T(_("%1 of %2"), self.page, pages), 13, { color = GRAY }),
                    arrow("›", 1, self.page < pages),
                }),
            })
        )
    end
    return page
end

function KindleHome:turn(distance)
    local target = self.page + distance
    if target < 1 or target > (self.pages or 1) then return end
    self.page = target
    self:refresh()
end

--- Summarize reading time, streaks and finished books.
function KindleHome:statsPage(width, height)
    local report = self.report
    if not report then
        return CenterContainer:new({
            dimen = box(width, height),
            text(_("Connect to see your statistics"), 16, { color = GRAY }),
        })
    end
    local group_widget = VerticalGroup:new({ align = "left" })
    local today = math.max(tonumber(report.today.seconds) or 0, self.local_today or 0)
    local days = report.days
    local week, month = 0, 0
    for index, day in ipairs(days) do
        month = month + day.seconds
        if index > #days - 7 then week = week + day.seconds end
    end
    local cells = {
        { duration(today), _("Today") },
        { duration(week), _("Last 7 days") },
        {
            report.streak.current == 1 and _("1 day") or T(_("%1 days"), tonumber(report.streak.current) or 0),
            T(_("Streak · Best %1"), tonumber(report.streak.longest) or 0),
        },
    }
    local row = HorizontalGroup:new({ align = "top" })
    for index, column_width in ipairs(Home.split(width, 3, 0)) do
        table.insert(
            row,
            LeftContainer:new({
                dimen = box(column_width, pixels(58)),
                VerticalGroup:new({
                    align = "left",
                    TextWidget:new({
                        text = cells[index][1],
                        face = Font:getFace("tfont", 24),
                        bold = true,
                        max_width = column_width - pixels(8),
                    }),
                    text(cells[index][2], 13, { color = GRAY, w = column_width - pixels(8) }),
                }),
            })
        )
    end
    table.insert(group_widget, row)
    table.insert(group_widget, verticalSpace(pixels(20)))
    local function head(first, second)
        table.insert(
            group_widget,
            OverlapGroup:new({
                dimen = box(width, pixels(24)),
                LeftContainer:new({ dimen = box(width, pixels(24)), text(first, 16, { bold = true }) }),
                RightContainer:new({ dimen = box(width, pixels(24)), text(second or "", 13, { color = GRAY }) }),
            })
        )
        table.insert(group_widget, verticalSpace(pixels(10)))
    end

    head(_("Last 30 days"), T(_("%1 across all devices"), duration(month)))
    local maximum = 1
    for _, day in ipairs(days) do
        maximum = math.max(maximum, day.seconds)
    end
    local chart_height = math.min(pixels(110), math.max(pixels(45), height - pixels(300)))
    local chart = HorizontalGroup:new({ align = "bottom" })
    local labels = OverlapGroup:new({ dimen = box(width, pixels(18)) })
    local gap = pixels(4)
    local left = 0
    for index, bar_width in ipairs(Home.split(width, #days, gap)) do
        local value = days[index].seconds
        if index > 1 then
            table.insert(chart, horizontalSpace(gap))
            left = left + gap
        end
        table.insert(
            chart,
            value > 0
                    and rectangle(
                        bar_width,
                        math.max(pixels(3), math.floor(chart_height * value / maximum)),
                        index == #days and BLACK or Blitbuffer.COLOR_GRAY_7 or GRAY
                    )
                or rectangle(bar_width, 2, LIGHT)
        )
        if (index - 2) % 7 == 0 then
            table.insert(
                labels,
                at(text(tostring(tonumber(days[index].date:sub(9))), 12, { color = GRAY }), left, 0)
            )
        end
        left = left + bar_width
    end
    table.insert(group_widget, BottomContainer:new({ dimen = box(width, chart_height), chart }))
    table.insert(group_widget, verticalSpace(pixels(4)))
    table.insert(group_widget, labels)
    table.insert(group_widget, verticalSpace(pixels(20)))

    local done = {}
    for _, record in ipairs(self.remote_started or {}) do
        if record.finished and record.entry then done[#done + 1] = record end
    end
    table.sort(done, function(first, second) return (first.time or 0) > (second.time or 0) end)
    head(_("Books finished"), T(_("%1 books"), #done))
    local covers = HorizontalGroup:new({ align = "top" })
    local available = height - group_widget:getSize().h - pixels(28)
    group_widget:resetLayout()
    if available < pixels(40) then return group_widget end
    local widths = Home.split(width, 5, pixels(12))
    for index = 1, math.min(5, #done) do
        local record = done[index]
        widths[index] = math.min(widths[index], math.floor(available / 1.5))
        if index > 1 then table.insert(covers, horizontalSpace(pixels(12))) end
        local entry = self.by_document[record.document] or record.entry
        table.insert(
            covers,
            Item:new({
                width = widths[index],
                height = math.floor(widths[index] * 1.5) + pixels(24),
                callback = function() self.browser:showDetails(entry) end,
                VerticalGroup:new({
                    align = "left",
                    coverBox(
                        record.title,
                        self:bookStatus(entry).cover,
                        widths[index],
                        math.floor(widths[index] * 1.5)
                    ),
                    verticalSpace(pixels(4)),
                    text(record.time and os.date("%d/%m", record.time) or "", 12, { color = GRAY }),
                }),
            })
        )
    end
    table.insert(group_widget, covers)
    return group_widget
end

--- Switch tabs and reset the page and open group.
function KindleHome:go(tab)
    self.tab, self.drill, self.page, self.pages = tab, nil, 1, 1
    if tab == "stats" and self.plugin:ready() and NetworkMgr:isOnline() then self:loadReport() end
    self:refresh()
end

function KindleHome:navigation()
    local screen_width, height = self.dimen.w, pixels(40)
    local tabs = {
        { "home", _("Home") },
        { "library", _("My library") },
        { "folders", _("Folders") },
        { "stats", _("Statistics") },
    }
    local menu_width = pixels(56)
    local row = HorizontalGroup:new({ align = "top" })
    for index, cell_width in ipairs(Home.split(screen_width - menu_width, #tabs, 0)) do
        local tab = tabs[index]
        local active = self.tab == tab[1]
        local label =
            text(tab[2], 13, { bold = active, color = not active and GRAY or nil, w = cell_width - pixels(4) })
        local label_width = label:getSize().w
        table.insert(
            row,
            Item:new({
                width = cell_width,
                height = height,
                callback = function() self:go(tab[1]) end,
                OverlapGroup:new({
                    dimen = box(cell_width, height),
                    CenterContainer:new({ dimen = box(cell_width, height), label }),
                    at(
                        rectangle(active and label_width or 1, active and pixels(2) or 1, active and BLACK or WHITE),
                        math.floor((cell_width - label_width) / 2),
                        0
                    ),
                }),
            })
        )
    end
    table.insert(
        row,
        Item:new({
            width = menu_width,
            height = height,
            callback = function() self:showMenu() end,
            CenterContainer:new({ dimen = box(menu_width, height), text(ICON.bars, 15) }),
        })
    )
    return VerticalGroup:new({ align = "left", rectangle(screen_width, 1, LIGHT), row }), height + 1
end

local Sheet = InputContainer:extend({ groups = nil })
function Sheet:actionRow(actions, widths, height)
    local row = HorizontalGroup:new({ align = "top" })
    local icon_size = height < pixels(55) and 16 or 22
    for index, action in ipairs(actions) do
        local width = widths[index]
        local function activate()
            self:onClose()
            action[3]()
        end
        local content = VerticalGroup:new({
            align = "center",
            text(ICON[action[1]], icon_size),
            verticalSpace(pixels(3)),
            text(action[2], 13, { w = width - pixels(4) }),
        })
        table.insert(
            row,
            Item:new({
                width = width,
                height = height,
                callback = activate,
                CenterContainer:new({ dimen = box(width, height), content }),
            })
        )
    end
    return row
end

function Sheet:init()
    local screen_width, screen_height = Screen:getWidth(), Screen:getHeight()
    self.dimen = Geom:new({ x = 0, y = 0, w = screen_width, h = screen_height })
    local margin, width = pixels(16), screen_width - 2 * pixels(16)
    local column = VerticalGroup:new({ align = "left", verticalSpace(pixels(12)) })
    local menu_height = math.max(pixels(40), math.min(pixels(66), math.floor((screen_height - pixels(175)) / 4)))
    for group_index, group in ipairs(self.groups) do
        if group_index > 1 then
            table.insert(column, verticalSpace(pixels(6)))
            table.insert(column, rectangle(width, 1, LIGHT))
            table.insert(column, verticalSpace(pixels(10)))
        end
        table.insert(column, text(group[1], 13, { color = GRAY }))
        table.insert(column, verticalSpace(pixels(4)))
        local columns = 5
        local widths = Home.split(width, columns, 0)
        table.insert(column, self:actionRow(group[2], widths, menu_height))
    end
    table.insert(column, verticalSpace(pixels(10)))
    local height = column:getSize().h + pixels(2)
    self.panel = Geom:new({ x = 0, y = screen_height - height, w = screen_width, h = height })
    self.ges_events = {
        TapOut = { GestureRange:new({ ges = "tap", range = self.dimen }) },
        Swipe = { GestureRange:new({ ges = "swipe", range = self.dimen }) },
    }
    self[1] = VerticalGroup:new({
        align = "left",
        verticalSpace(screen_height - height),
        rectangle(screen_width, pixels(2)),
        FrameContainer:new({
            width = screen_width,
            height = height - pixels(2),
            padding = 0,
            margin = 0,
            bordersize = 0,
            background = WHITE,
            LeftContainer:new({
                dimen = box(screen_width, height - pixels(2)),
                HorizontalGroup:new({ horizontalSpace(margin), column }),
            }),
        }),
    })
end
function Sheet:onTapOut(_, gesture)
    if gesture.pos.y < self.panel.y then self:onClose() end
    return true
end
function Sheet:onSwipe()
    self:onClose()
    return true
end
function Sheet:onClose()
    UIManager:close(self, "ui", self.panel)
    return true
end

--- Show KOReader and OPDShelf actions supported by the device.
function KindleHome:showMenu()
    local ui = self.plugin.ui
    local function send(name)
        return function() ui:handleEvent(Event:new(name)) end
    end
    local function yes(what) return Device[what] and Device[what](Device) end
    local quick = {}
    if yes("hasWifiToggle") then quick[#quick + 1] = { "wifi", _("Wi-Fi"), send("ToggleWifi") } end
    if yes("hasFrontlight") then quick[#quick + 1] = { "bulb", _("Light"), send("ShowFlDialog") } end
    quick[#quick + 1] = { "moon", _("Night mode"), send("ToggleNightMode") }
    quick[#quick + 1] = { "tablet", _("Rotate"), send("IterateRotation") }
    quick[#quick + 1] = { "sync", _("Sync"), function() self:refreshAll() end }
    local device = {}
    if yes("canSuspend") then device[#device + 1] = { "bed", _("Suspend"), send("RequestSuspend") } end
    device[#device + 1] = {
        "out",
        _("Exit"),
        function()
            self:onClose()
            ui:handleEvent(Event:new("Exit"))
        end,
    }
    if yes("canRestart") then
        device[#device + 1] = { "rotate", _("Restart app"), function() UIManager:askForRestart() end }
    end
    if yes("canReboot") then
        device[#device + 1] = { "undo", _("Reboot"), function() UIManager:askForReboot() end }
    end
    if yes("canPowerOff") then
        device[#device + 1] = { "power", _("Power off"), function() UIManager:askForPowerOff() end }
    end
    local sheet = Sheet:new({
        groups = {
            { _("Quick actions"), quick },
            {
                "KOReader",
                {
                    { "folder", _("Browse files"), function() self:openNative("files") end },
                    { "bars", _("KOReader menu"), function() self:openNative("menu") end },
                    { "history", _("History"), function() self:openNative("history") end },
                    { "star", _("Favorites"), function() self:openNative("favorites") end },
                    { "box", _("Collections"), function() self:openNative("collections") end },
                },
            },
            {
                "OPDShelf",
                {
                    { "search", _("Search"), function() self:openLibrary(true) end },
                    { "cog", _("Settings"), function() self:showSettings() end },
                    { "info", _("Status"), function() self.plugin:showStatus() end },
                },
            },
            { _("Device"), device },
        },
    })
    UIManager:show(sheet, "ui", sheet.panel)
    return sheet
end

local HOME = {
    { "reading", _("In progress") },
    { "new", _("New") },
    { "series", _("Series") },
    { "articles", _("Articles") },
}
local LIBRARY = {
    { "all", _("All") },
    { "here", _("On device") },
    { "missing", _("Not downloaded") },
    { "authors", _("Authors") },
    { "series", _("Series") },
}

--- Rebuild the visible page using the current orientation and available space.
function KindleHome:refresh()
    if self.closed then return end
    if self[1] then self[1]:free() end
    self.sp = Home.spacing()
    self.shown_entries, self.shown_local = {}, {}
    self.clock_widget, self.status_bar = nil, nil
    local screen_width, screen_height, margin = self.dimen.w, self.dimen.h, pixels(16)
    local width = screen_width - 2 * margin
    local navigation, navigation_height = self:navigation()
    local column = VerticalGroup:new({ align = "left", verticalSpace(pixels(12)) })
    local function leave()
        self.page, self.drill = self.back_page or 1, nil
        self:refresh()
    end
    if self.drill then
        table.insert(column, self:heading(width, self.drill.title, leave))
        local list, bytes = self:missing(self.drill.entries)
        local height = pixels(34)
        local line = OverlapGroup:new({
            dimen = box(width, height),
            LeftContainer:new({
                dimen = box(width, height),
                text(
                    #list == 0 and T(_("%1 books, all downloaded"), #self.drill.entries)
                        or T(_("%1 books, %2 not downloaded"), #self.drill.entries, #list),
                    14,
                    { color = GRAY }
                ),
            }),
        })
        if #list > 0 then
            local label = HorizontalGroup:new({
                align = "center",
                text(ICON.down, 14),
                horizontalSpace(pixels(8)),
                text(T(_("Download %1 (%2)"), #list, Browser.formatSize(bytes) or "?"), 14, { bold = true }),
            })
            local bar_width = label:getSize().w + pixels(24)
            table.insert(
                line,
                at(
                    Item:new({
                        width = bar_width,
                        height = height,
                        callback = function() self:downloadAll(self.drill.entries) end,
                        FrameContainer:new({
                            width = bar_width,
                            height = height,
                            bordersize = 1,
                            padding = 0,
                            margin = 0,
                            CenterContainer:new({ dimen = box(bar_width - 2, height - 2), label }),
                        }),
                    }),
                    width - bar_width,
                    0
                )
            )
        end
        table.insert(column, line)
        table.insert(column, verticalSpace(pixels(12)))
    elseif self.tab == "home" then
        table.insert(column, self:hero(width))
        table.insert(column, verticalSpace(pixels(12)))
        table.insert(
            column,
            self:strip(width, HOME, self.home_filter, function(filter) self.home_filter = filter end)
        )
        table.insert(column, verticalSpace(pixels(12)))
    elseif self.tab == "library" then
        table.insert(column, self:heading(width, _("My library")))
        table.insert(column, verticalSpace(pixels(8)))
        table.insert(
            column,
            self:strip(width, LIBRARY, self.library_filter, function(filter) self.library_filter = filter end)
        )
        table.insert(column, verticalSpace(pixels(12)))
    else
        table.insert(column, self:heading(width, self.tab == "folders" and _("Folders") or _("Statistics")))
        table.insert(column, verticalSpace(pixels(12)))
    end
    local room = screen_height - navigation_height - column:getSize().h
    column:resetLayout()
    table.insert(column, self.tab == "stats" and self:statsPage(width, room) or self:content(width, room))
    self[1] = FrameContainer:new({
        width = screen_width,
        height = screen_height,
        bordersize = 0,
        padding = 0,
        margin = 0,
        background = WHITE,
        OverlapGroup:new({
            dimen = self.dimen:copy(),
            HorizontalGroup:new({ align = "top", horizontalSpace(margin), column }),
            VerticalGroup:new({ align = "left", verticalSpace(screen_height - navigation_height), navigation }),
        }),
    })
    UIManager:setDirty(self, "ui")
    self:fetchCovers()
end

--- Yield between thumbnails and discard queued work when the user changes page.
function KindleHome:fetchCovers()
    if self.closed then return end
    local run = {}
    self.cover_run = run
    local queue = {}
    for _, entry in ipairs(self.shown_entries or {}) do
        if not entry.cover_failed then queue[#queue + 1] = entry end
    end
    local received, index = 0, 0
    local function step()
        if self.closed or self.cover_run ~= run then return end
        index = index + 1
        if queue[index] then
            received = received + self:downloadThumbnails({ queue[index] })
        elseif self.shown_local[1] and self:extractCover(self.shown_local[1]) then
            received = received + 1
        end
        if received >= 4 or index > #queue then
            if received > 0 then self:refresh() end
            return
        end
        UIManager:scheduleIn(0.02, step)
    end
    UIManager:scheduleIn(0.1, step)
end

function KindleHome:clockText() return Home.clockText(self):match("^(.-) · ") or os.date("%H:%M") end

function KindleHome:onNetworkConnected()
    if self.offline or self.connected == false then self:loadRemote() end
end

function KindleHome:onNetworkDisconnected()
    self.offline = true
    self:refresh()
end

--- Page horizontally and delegate pull-to-refresh and top-edge gestures to KOReader.
function KindleHome:onSwipe(argument, gesture)
    if gesture.direction == "west" then
        self:turn(1)
        return true
    end
    if gesture.direction == "east" then
        if self.page > 1 then
            self:turn(-1)
        elseif self.drill then
            self.page, self.drill = self.back_page or 1, nil
            self:refresh()
        end
        return true
    end
    return Home.onSwipe(self, argument, gesture)
end

return KindleHome
