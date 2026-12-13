-- Checkboxes: "[ ]" becomes an empty box, "[x]" or "[X]" a ticked box (commands defined in setup.tex).
-- Inline code, links and footnote/reference syntax are not touched, because pandoc parses them
-- into other elements. Pandoc's task_lists extension must be off, so that "- [ ] item" also arrives here.

local EMPTY = '\\texorpdfstring{\\dpsgBallotBox}{[ ]}'
local CHECKED = '\\texorpdfstring{\\dpsgBallotBoxX}{[x]}'

local function raw(latex)
    return pandoc.RawInline('latex', latex)
end

local function addStr(list, text)
    if text ~= '' then list:insert(pandoc.Str(text)) end
end

-- like the frontend preview: no box when directly followed by "(", "[" or ":"
local function blocksBox(nextChar)
    return nextChar == '(' or nextChar == '[' or nextChar == ':'
end

-- split a Str at every "[x]" / "[X]"; following = the character after text (it was cut off)
local function splitStr(text, out, following)
    local pos = 1
    while true do
        local s, e = text:find('%[[xX]%]', pos)
        if not s then break end
        local nextChar = e < #text and text:sub(e + 1, e + 1) or (following or '')
        if blocksBox(nextChar) then
            addStr(out, text:sub(pos, e))
        else
            addStr(out, text:sub(pos, s - 1))
            out:insert(raw(CHECKED))
        end
        pos = e + 1
    end
    addStr(out, text:sub(pos))
end

function Inlines(inlines)
    local out = pandoc.List()
    local i = 1
    while i <= #inlines do
        local a, sp, b = inlines[i], inlines[i + 1], inlines[i + 2]
        -- "[ ]" is parsed as Str "…[", Space, Str "]…"
        if a.t == 'Str' and a.text:sub(-1) == '[' and sp and sp.t == 'Space'
            and b and b.t == 'Str' and b.text:sub(1, 1) == ']' and not blocksBox(b.text:sub(2, 2)) then
            splitStr(a.text:sub(1, -2), out, '[')
            out:insert(raw(EMPTY))
            -- the rest of b may itself contain "[x]", or end in "[" for the next "[ ]"
            inlines[i + 2] = pandoc.Str(b.text:sub(2))
            if inlines[i + 2].text == '' then
                i = i + 3
            else
                i = i + 2
            end
        elseif a.t == 'Str' then
            splitStr(a.text, out)
            i = i + 1
        else
            out:insert(a)
            i = i + 1
        end
    end
    return out
end
