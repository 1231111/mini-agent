// Small non-validating XML reader for bounded local JUnit evidence. No DTD,
// external entities or processing instructions are evaluated. Comments and
// CDATA are text, never an alternative source of element structure.
export function parseXmlDocument(xml) {
    const fail = () => { throw new Error('INVALID_DATA_TEST_REPORT_XML'); };
    if (typeof xml !== 'string' || xml.length > 32 * 1024 * 1024) fail();
    const stack = []; let root, offset = 0, nodes = 0, declarationSeen = false;
    const name = /^[A-Za-z_][A-Za-z0-9_.:-]*$/;
    const decode = text => text.replace(/&([^;]*);|&/g, (match, entity) => {
        if (entity === 'amp') return '&';
        if (entity === 'lt') return '<';
        if (entity === 'gt') return '>';
        if (entity === 'quot') return '"';
        if (entity === 'apos') return "'";
        let code;
        if (/^#x[0-9a-f]+$/i.test(entity || '')) code = parseInt(entity.slice(2), 16);
        else if (/^#[0-9]+$/.test(entity || '')) code = Number(entity.slice(1));
        if (!Number.isSafeInteger(code) || code > 0x10ffff || code < 0x20 && ![9, 10, 13].includes(code)
            || code >= 0xd800 && code <= 0xdfff || [0xfffe, 0xffff].includes(code)) fail();
        return String.fromCodePoint(code);
    });
    while (offset < xml.length) {
        if (xml[offset] !== '<') {
            const end = xml.indexOf('<', offset), stop = end < 0 ? xml.length : end;
            const value = xml.slice(offset, stop);
            if (!stack.length && value.trim()) fail();
            if (value.includes(']]>')) fail(); decode(value); offset = stop; continue;
        }
        if (xml.startsWith('<!--', offset)) {
            const end = xml.indexOf('-->', offset + 4);
            if (end < 0 || xml.slice(offset + 4, end).includes('--')) fail();
            offset = end + 3; continue;
        }
        if (xml.startsWith('<![CDATA[', offset)) {
            const end = xml.indexOf(']]>', offset + 9);
            if (!stack.length || end < 0) fail(); offset = end + 3; continue;
        }
        if (xml.startsWith('<?', offset)) {
            const end = xml.indexOf('?>', offset + 2);
            if (end < 0 || declarationSeen || root || stack.length || xml.slice(0, offset).trim()
                || !/^<\?xml\s+version\s*=\s*["']1\.0["'](?:\s+encoding\s*=\s*["'][A-Za-z0-9._-]+["'])?(?:\s+standalone\s*=\s*["'](?:yes|no)["'])?\s*\?>$/.test(xml.slice(offset, end + 2))) fail();
            declarationSeen = true; offset = end + 2; continue;
        }
        if (xml.startsWith('<!', offset)) fail();
        let end = offset + 1, quote;
        while (end < xml.length) {
            const char = xml[end];
            if (quote) { if (char === quote) quote = undefined; }
            else if (char === '"' || char === "'") quote = char;
            else if (char === '>') break;
            else if (char === '<') fail();
            end++;
        }
        if (end >= xml.length || quote) fail();
        let token = xml.slice(offset + 1, end); offset = end + 1;
        if (token.startsWith('/')) {
            const closing = token.slice(1).trim();
            if (!name.test(closing) || !stack.length || stack.pop().name !== closing) fail();
            continue;
        }
        const selfClosing = token.endsWith('/'); if (selfClosing) token = token.slice(0, -1);
        const first = token.match(/^([A-Za-z_][A-Za-z0-9_.:-]*)/); if (!first) fail();
        const element = { name: first[1], attributes: new Map(), children: [] };
        let rest = token.slice(first[0].length);
        while (rest.length) {
            if (!/^\s/.test(rest)) fail(); rest = rest.trimStart(); if (!rest) break;
            const attribute = rest.match(/^([A-Za-z_][A-Za-z0-9_.:-]*)\s*=\s*(["'])([\s\S]*?)\2/);
            if (!attribute || attribute[3].includes('<') || element.attributes.has(attribute[1]) || element.attributes.size >= 256) fail();
            element.attributes.set(attribute[1], decode(attribute[3])); rest = rest.slice(attribute[0].length);
        }
        if (++nodes > 100000 || stack.length >= 32) fail();
        if (stack.length) stack.at(-1).children.push(element);
        else { if (root) fail(); root = element; }
        if (!selfClosing) stack.push(element);
    }
    if (!root || stack.length) fail();
    return root;
}
