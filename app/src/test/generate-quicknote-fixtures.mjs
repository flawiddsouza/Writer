// Writes the test fixtures in resources/quicknote/ from Quick Note's own merge and crypto code,
// so Writer's Kotlin ports are checked against what Quick Note really does.
//
//   node app/src/test/generate-quicknote-fixtures.mjs <path to the quick-note repo>
//
// Run it again after Quick Note changes Web-UI/src/merge.js or Web-UI/src/crypto.js.
import { writeFileSync, mkdirSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const quickNote = process.argv[2]
if(!quickNote) {
    console.error('usage: node generate-quicknote-fixtures.mjs <path to the quick-note repo>')
    process.exit(1)
}
const source = file => pathToFileURL(resolve(quickNote, 'Web-UI/src', file)).href
const { mergeText } = await import(source('merge.js'))
const crypto = await import(source('crypto.js'))

const out = join(dirname(fileURLToPath(import.meta.url)), 'resources', 'quicknote')
mkdirSync(out, { recursive: true })

// a fixed seed, so the fixtures only change when Quick Note's code does
let seed = 42
const random = () => { seed = (seed * 1664525 + 1013904223) % 4294967296; return seed / 4294967296 }
const pick = list => list[Math.floor(random() * list.length)]

// Few distinct lines, so both sides often touch the same lines, repeat lines and make the same edit.
const pool = ['a', 'b', 'c', 'd', 'e', '', 'one', 'two']
function edit(lines) {
    const result = [...lines]
    const edits = Math.floor(random() * 4)
    for(let count = 0; count < edits; count++) {
        const at = Math.floor(random() * (result.length + 1))
        const kind = random()
        if(kind < 0.35) {
            result.splice(at, 0, pick(pool))
        } else if(kind < 0.7 && result.length > 0) {
            result.splice(Math.min(at, result.length - 1), 1)
        } else if(result.length > 0) {
            result[Math.min(at, result.length - 1)] = pick(pool)
        }
    }
    return result
}
const text = lines => lines.join('\n')

const merge = []
for(let index = 0; index < 3000; index++) {
    const base = Array.from({ length: Math.floor(random() * 8) }, () => pick(pool))
    const local = edit(base)
    const server = random() < 0.1 ? [...local] : edit(base)
    const result = mergeText(text(base), text(local), text(server))
    merge.push({ base: text(base), local: text(local), server: text(server), text: result.text, conflict: result.conflict })
}
writeFileSync(join(out, 'merge-cases.json'), JSON.stringify(merge, null, 1) + '\n')

// Keys stretched from passwords, and data wrapped and encrypted by Quick Note, for Writer to read.
const keys = []
for(const password of ['', 'password', 'ünïcödé 日本語 🎉 correct horse']) {
    const salt = crypto.randomSalt()
    const masterKey = await crypto.deriveMasterKey(password, salt)
    const dataKey = crypto.generateDataKey()
    keys.push({ password, salt, masterKey, authKey: await crypto.authKey(masterKey), dataKey, wrappedKey: await crypto.wrapKey(dataKey, masterKey) })
}
const dataKey = crypto.generateDataKey()
const texts = []
for(const [plain, label] of [['', 'n1:title'], ['hello', 'n1:content'], ['ünïcödé 日本語 🎉\n\ttabs', 'abc_DEF-123:name'], ['line one\nline two\n'.repeat(500), 'n2:content']]) {
    texts.push({ plain, label, sealed: await crypto.encryptText(dataKey, plain, label) })
}
writeFileSync(join(out, 'crypto-vectors.json'), JSON.stringify({ keys, dataKey, texts }, null, 1) + '\n')
console.log(`wrote ${merge.length} merge cases and ${keys.length} key and ${texts.length} text vectors to ${out}`)
