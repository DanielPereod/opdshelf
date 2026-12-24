--[[--
The last point set by hand ("Set as last position"), drawn on the page as a
bar before its first word and a line under it, with an arrow in the margin of
that line to find it at a glance. It is never taken for a highlight. It stays
until another point replaces it, here or on any other device, like in the web
reader and the Android app.

It is drawn over the page by the reader's view, and is not a highlight of
KOReader: it is not saved in the book's highlights or sent as one.
--]]

local Point = {}
Point.__index = Point

--- Compute marker rectangles in screen pixels for the first word of the selection.
-- Returns nil for empty lines and omits the arrow when the left margin is too narrow.
function Point.layout(box, line_width, margin)
    if type(box) ~= "table" or not box.h or box.h <= 0 then return nil end
    local bar_left = math.max(0, box.x - 1 - line_width)
    local arrow_right = math.min(margin or 0, bar_left) - line_width
    local arrow_width = math.min(math.floor(box.h / 2), arrow_right)
    local arrow
    if arrow_width >= 2 * line_width then
        arrow = {
            x = arrow_right - arrow_width,
            y = box.y + math.floor(box.h / 2) - arrow_width,
            w = arrow_width,
            h = arrow_width * 2,
        }
    end
    return {
        bar = { x = bar_left, y = box.y, w = line_width, h = box.h },
        foot = { x = bar_left, y = box.y + box.h - line_width, w = box.x + (box.w or 0) - bar_left, h = line_width },
        arrow = arrow,
    }
end

--- `plugin.point` holds the xpointer of the point; `plugin.ui.document` the book.
function Point.new(plugin)
    local Geom = require("ui/geometry")
    local Screen = require("device").screen
    return setmetatable({
        plugin = plugin,
        dimen = Geom:new{ x = 0, y = 0, w = Screen:getWidth(), h = Screen:getHeight() },
    }, Point)
end

--- The screen box of the first word at the point, if it is on the page shown.
function Point:box()
    local xp = self.plugin.point
    local doc = self.plugin.ui and self.plugin.ui.document
    if type(xp) ~= "string" or not doc or doc.info.has_pages then return nil end
    local ok, here = pcall(doc.isXPointerInCurrentPage, doc, xp)
    if not ok or not here then return nil end
    local got, word_end = pcall(doc.getNextVisibleWordEnd, doc, xp)
    if not got or type(word_end) ~= "string" then word_end = xp end
    local found, boxes = pcall(doc.getScreenBoxesFromPositions, doc, xp, word_end, true)
    if not found or type(boxes) ~= "table" then return nil end
    return boxes[1]
end

--- Paint the visible point over the reader view without changing book annotations.
function Point:paintTo(buffer, offset_left, offset_top)
    local box = self:box()
    if not box then return end
    local Screen = require("device").screen
    local Blitbuffer = require("ffi/blitbuffer")
    local document = self.plugin.ui.document
    local success, margins = pcall(document.getPageMargins, document)
    local margin = success and type(margins) == "table" and margins.left or 0
    local spot = Point.layout(box, math.max(2, Screen:scaleBySize(2)), margin)
    if not spot then return end
    for _, rectangle in ipairs({ spot.bar, spot.foot }) do
        buffer:paintRect(offset_left + rectangle.x, offset_top + rectangle.y, rectangle.w, rectangle.h, Blitbuffer.COLOR_BLACK)
    end
    local arrow = spot.arrow
    if not arrow then return end
    for column = 0, arrow.w - 1 do
        buffer:paintRect(offset_left + arrow.x + column, offset_top + arrow.y + column, 1, arrow.h - 2 * column, Blitbuffer.COLOR_BLACK)
    end
end

return Point
