--[[--
Offline catalog for the Kindle home screen. Only data used by the shelf is
stored, in a file separate from account settings. Calls run on the UI thread.
@module opdshelf_catalog
--]]
local DataStorage = require("datastorage")
local LuaSettings = require("luasettings")
local Home = require("opdshelf_home")
local _ = require("opdshelf_i18n")

local Catalog = {}

local function libraryFile() return LuaSettings:open(DataStorage:getSettingsDir() .. "/opdshelf_library.lua") end

local function nonempty(value)
    if type(value) == "string" and value ~= "" then return value end
end

-- KOReader's JSON decoder represents null with a function that LuaSettings cannot serialize.
local function bookMetadata(book)
    if type(book) ~= "table" or not nonempty(book.path) then return nil end
    local authors = {}
    if type(book.authors) == "table" then
        for _, name in ipairs(book.authors) do
            if nonempty(name) then authors[#authors + 1] = name end
        end
    end
    return {
        title = nonempty(book.title) or book.path,
        path = book.path,
        folder = nonempty(book.folder) or "",
        authors = authors,
        description = nonempty(book.description),
        document = nonempty(book.document),
        series = nonempty(book.series),
        series_index = nonempty(book.series_index) or tonumber(book.series_index),
        language = nonempty(book.language),
        modified = tonumber(book.modified) or 0,
        is_article = book.is_article == true,
        size = tonumber(book.size),
        has_cover = book.has_cover ~= false,
        cover_version = nonempty(book.cover_version) or tonumber(book.cover_version),
    }
end

--- Read the last successful response for this server and login, or nil on a cache miss.
function Catalog.read(client)
    local file = libraryFile()
    local server = file:readSetting("server")
    if not server then return nil end
    if server ~= client.server or file:readSetting("username") ~= client.username then
        return nil, "account changed"
    end
    local books = file:readSetting("books")
    if type(books) == "table" then return books end
end

--- Fetch metadata and keep the previous cache on network errors or malformed responses.
function Catalog.fetch(client)
    local code, response = client:json_request("GET", "/api/books")
    if code ~= 200 or type(response) ~= "table" or type(response.books) ~= "table" then return nil, code end
    local books = {}
    for index, value in ipairs(response.books) do
        local book = bookMetadata(value)
        if not book then return nil, code end
        books[index] = book
    end
    local file = libraryFile()
    file:saveSetting("server", client.server)
    file:saveSetting("username", client.username)
    file:saveSetting("books", books)
    file:flush()
    return books, code
end

--- Convert catalog metadata to the entries used by KOReader's existing details and downloads.
function Catalog.entries(server, books)
    local entries, by_document = {}, {}
    for index, book in ipairs(books) do
        local entry = Home.entryFor(server, book.path, book.title)
        entry.authors, entry.summary, entry.document = book.authors, book.description, book.document
        entry.series, entry.series_index = book.series, book.series_index
        entry.folder, entry.modified, entry.article = book.folder, book.modified, book.is_article
        entry.language = book.language
        entry.acquisitions[1].length = book.size
        if not book.has_cover then
            entry.image, entry.thumbnail = nil, nil
        elseif book.cover_version then
            local suffix = "?v=" .. book.cover_version
            entry.image, entry.thumbnail = entry.image .. suffix, entry.thumbnail .. suffix
        end
        entries[index] = entry
        if entry.document then by_document[entry.document] = entry end
    end
    return entries, by_document
end

--- Order entries or groups by title.
function Catalog.byTitle(first, second) return first.title:lower() < second.title:lower() end

local function volumeOrder(first, second)
    local left = tonumber(first.series_index) or math.huge
    local right = tonumber(second.series_index) or math.huge
    if left ~= right then return left < right end
    return Catalog.byTitle(first, second)
end

local function groupNames(entry, key)
    if key == "authors" then return entry.authors end
    if key == "series" then return { entry.series } end
    return { entry.folder:match("^[^/]+") or _("No folder") }
end

--- Group books by top-level folder, series or author. Coauthors each get a copy in their group.
function Catalog.groups(entries, key)
    local groups, by_name = {}, {}
    for _, entry in ipairs(entries) do
        for _, name in ipairs(groupNames(entry, key)) do
            if not by_name[name] then
                by_name[name] = { group = true, title = name, entries = {} }
                groups[#groups + 1] = by_name[name]
            end
            table.insert(by_name[name].entries, entry)
        end
    end
    for _, group in ipairs(groups) do
        table.sort(group.entries, key == "series" and volumeOrder or Catalog.byTitle)
    end
    table.sort(groups, Catalog.byTitle)
    return groups
end

return Catalog
