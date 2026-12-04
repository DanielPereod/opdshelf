--[[--
The last point set by hand ("Set as last position"), drawn on the page as a
bar before its first word with a small flag at its top, so it is never taken
for a highlight. It stays until another point replaces it, here or on any
other device, like in the web reader and the Android app.

It is drawn over the page by the reader's view, and is not a highlight of
KOReader: it is not saved in the book's highlights or sent as one.
--]]

local Point = {}
Point.__index = Point

--- Where to draw, from the screen box of the point's first word and the
-- width of the bar: { bar = {x, y, w, h}, head = {x, y, w, h} }, or nil.
function Point.layout(box, bar_w)
    if type(box) ~= "table" or not box.h or box.h <= 0 then return nil end
    local gap = math.max(1, math.floor(bar_w / 2 + 0.5))
    local x = math.max(0, box.x - gap - bar_w)
    local head = bar_w * 3
    return {
        bar = { x = x, y = box.y, w = bar_w, h = box.h },
        -- A flag at the top of the bar, into the margin: it never covers the text
        head = { x = math.max(0, x + bar_w - head), y = box.y, w = head, h = math.min(head, box.h) },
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

function Point:paintTo(bb, x, y)
    local box = self:box()
    if not box then return end
    local Screen = require("device").screen
    local Blitbuffer = require("ffi/blitbuffer")
    local spot = Point.layout(box, math.max(2, Screen:scaleBySize(3)))
    if not spot then return end
    local bar, head = spot.bar, spot.head
    bb:paintRect(x + bar.x, y + bar.y, bar.w, bar.h, Blitbuffer.COLOR_BLACK)
    bb:paintRect(x + head.x, y + head.y, head.w, head.h, Blitbuffer.COLOR_BLACK)
end

return Point
