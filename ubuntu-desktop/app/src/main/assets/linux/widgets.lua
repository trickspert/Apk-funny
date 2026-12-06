-- macOS-style widget cards for conky (original drawing code, cairo).
require 'cairo'
pcall(require, 'cairo_xlib')

local FONT = 'Inter'
local function rr(cr, x, y, w, h, r)
    cairo_new_sub_path(cr)
    cairo_arc(cr, x + w - r, y + r, r, -math.pi / 2, 0)
    cairo_arc(cr, x + w - r, y + h - r, r, 0, math.pi / 2)
    cairo_arc(cr, x + r, y + h - r, r, math.pi / 2, math.pi)
    cairo_arc(cr, x + r, y + r, r, math.pi, 3 * math.pi / 2)
    cairo_close_path(cr)
end

local function shadow(cr, x, y, w, h, r)
    for i = 6, 1, -1 do
        rr(cr, x - i * 0.5, y - i * 0.2, w + i, h + i * 1.2, r + i * 0.5)
        cairo_set_source_rgba(cr, 0, 0, 0, 0.018)
        cairo_fill(cr)
    end
end

local function text(cr, s, x, y, size, weight, r, g, b, a, align)
    cairo_select_font_face(cr, FONT, CAIRO_FONT_SLANT_NORMAL, weight and CAIRO_FONT_WEIGHT_BOLD or CAIRO_FONT_WEIGHT_NORMAL)
    cairo_set_font_size(cr, size)
    cairo_set_source_rgba(cr, r, g, b, a or 1)
    local ext = cairo_text_extents_t:create()
    tolua.takeownership(ext)
    cairo_text_extents(cr, s, ext)
    local dx = 0
    if align == 'center' then dx = -(ext.width / 2 + ext.x_bearing)
    elseif align == 'right' then dx = -(ext.width + ext.x_bearing) end
    cairo_move_to(cr, x + dx, y)
    cairo_show_text(cr, s)
end

local function calendar(cr, x, y, s)
    shadow(cr, x, y, s, s, 20)
    rr(cr, x, y, s, s, 20); cairo_set_source_rgba(cr, 1, 1, 1, 0.97); cairo_fill(cr)
    local t = os.date('*t')
    text(cr, string.upper(os.date('%B')), x + 14, y + 22, 10, true, 0.92, 0.23, 0.21)
    local days = { 'S', 'M', 'T', 'W', 'T', 'F', 'S' }
    local cw = (s - 20) / 7
    for i = 1, 7 do text(cr, days[i], x + 10 + (i - 0.5) * cw, y + 40, 8.5, true, 0.45, 0.45, 0.48, 1, 'center') end
    local first = os.time({ year = t.year, month = t.month, day = 1, hour = 12 })
    local wd = tonumber(os.date('%w', first))
    local ndays = tonumber(os.date('%d', os.time({ year = t.year, month = t.month + 1, day = 0, hour = 12 })))
    local row, col = 0, wd
    for d = 1, ndays do
        local cx = x + 10 + (col + 0.5) * cw
        local cy = y + 58 + row * 16.5
        if d == t.day then
            cairo_arc(cr, cx, cy - 3.5, 7.5, 0, 2 * math.pi); cairo_set_source_rgba(cr, 0.95, 0.23, 0.21, 1); cairo_fill(cr)
            text(cr, tostring(d), cx, cy, 9, true, 1, 1, 1, 1, 'center')
        else
            local weekend = (col == 0 or col == 6)
            local c = weekend and 0.55 or 0.12
            text(cr, tostring(d), cx, cy, 9, true, c, c, c + 0.02, 1, 'center')
        end
        col = col + 1
        if col == 7 then col = 0; row = row + 1 end
    end
end

local function read_weather()
    local f = io.open(os.getenv('HOME') .. '/.cache/ubuntudesk/weather', 'r')
    if not f then return nil end
    local line = f:read('*l'); f:close()
    if not line then return nil end
    local p = {}
    for v in string.gmatch(line, '([^|]*)') do if v ~= '' or #p < 6 then table.insert(p, v) end end
    return p
end

local function weather(cr, x, y, s)
    shadow(cr, x, y, s, s, 20)
    local pat = cairo_pattern_create_linear(x, y, x, y + s)
    cairo_pattern_add_color_stop_rgba(pat, 0, 0.27, 0.53, 0.86, 1)
    cairo_pattern_add_color_stop_rgba(pat, 1, 0.42, 0.66, 0.92, 1)
    rr(cr, x, y, s, s, 20); cairo_set_source(cr, pat); cairo_fill(cr); cairo_pattern_destroy(pat)
    local w = read_weather()
    local city = w and w[1] ~= '' and w[1] or 'Weather'
    if #city > 16 then city = string.sub(city, 1, 15) .. '…' end
    text(cr, city, x + 14, y + 24, 12, true, 1, 1, 1)
    text(cr, w and (w[2] .. '°') or '--°', x + 12, y + 72, 40, false, 1, 1, 1)
    local cond = w and w[3] or 'Connecting…'
    if #cond > 20 then cond = string.sub(cond, 1, 19) .. '…' end
    -- small sun / cloud mark
    cairo_arc(cr, x + 20, y + 98, 5, 0, 2 * math.pi); cairo_set_source_rgba(cr, 1, 0.84, 0.2, 1); cairo_fill(cr)
    text(cr, cond, x + 14, y + 122, 10, true, 1, 1, 1)
    if w then text(cr, 'H:' .. w[4] .. '°  L:' .. w[5] .. '°', x + 14, y + 138, 10, true, 1, 1, 1, 0.92) end
end

local function meminfo()
    local total, avail
    local f = io.open('/proc/meminfo', 'r')
    if not f then return nil end
    for line in f:lines() do
        local k, v = string.match(line, '^(%w+):%s+(%d+)')
        if k == 'MemTotal' then total = tonumber(v) elseif k == 'MemAvailable' then avail = tonumber(v) end
    end
    f:close()
    if total and avail then return (total - avail) / total, total end
end

local function bar(cr, x, y, w, frac, r, g, b)
    rr(cr, x, y, w, 8, 4); cairo_set_source_rgba(cr, 0, 0, 0, 0.08); cairo_fill(cr)
    if frac and frac > 0 then rr(cr, x, y, math.max(8, w * math.min(frac, 1)), 8, 4); cairo_set_source_rgba(cr, r, g, b, 1); cairo_fill(cr) end
end

local function system(cr, x, y, w, h)
    shadow(cr, x, y, w, h, 20)
    rr(cr, x, y, w, h, 20); cairo_set_source_rgba(cr, 0.98, 0.98, 0.99, 0.95); cairo_fill(cr)
    text(cr, os.date('%A'), x + 16, y + 26, 11, true, 0.92, 0.23, 0.21)
    local hm = tostring(tonumber(os.date('%I'))) .. os.date(':%M')
    text(cr, hm, x + 16, y + 66, 34, false, 0.1, 0.1, 0.12)
    text(cr, os.date('%p'), x + 16 + 34 * 0.58 * #hm + 4, y + 66, 12, true, 0.45, 0.45, 0.48)
    local mf, mt = meminfo()
    local col = x + w / 2 + 6
    local bw = w / 2 - 22
    text(cr, 'Memory', col, y + 30, 9.5, true, 0.35, 0.35, 0.38)
    bar(cr, col, y + 37, bw, mf, 0.2, 0.6, 1.0)
    local df = conky_parse('${fs_used_perc /}')
    text(cr, 'Storage', col, y + 64, 9.5, true, 0.35, 0.35, 0.38)
    bar(cr, col, y + 71, bw, (tonumber(df) or 0) / 100, 0.36, 0.78, 0.39)
    local up = conky_parse('${fs_free /}')
    text(cr, (up or '') .. ' free', col, y + 96, 8.5, false, 0.45, 0.45, 0.48)
    if mt then text(cr, string.format('%.1f GB RAM', mt / 1048576), x + 16, y + 96, 8.5, false, 0.45, 0.45, 0.48) end
end

function conky_draw_widgets()
    if conky_window == nil then return end
    local cs = cairo_xlib_surface_create(conky_window.display, conky_window.drawable, conky_window.visual,
        conky_window.width, conky_window.height)
    local cr = cairo_create(cs)
    cairo_set_operator(cr, CAIRO_OPERATOR_SOURCE)
    cairo_set_source_rgba(cr, 0, 0, 0, 0); cairo_paint(cr)
    cairo_set_operator(cr, CAIRO_OPERATOR_OVER)
    local s = 158
    calendar(cr, 6, 6, s)
    weather(cr, 6 + s + 14, 6, s)
    system(cr, 6, 6 + s + 14, s * 2 + 14, 112)
    cairo_destroy(cr)
    cairo_surface_destroy(cs)
end
