import type { Log, MessageRecord } from './logger'

export interface Saved {
	deleted: boolean
	highlighted: boolean
	edits: string[]
	removed: string[]
	message: any
}

// account ID -> channel ID -> message ID
export type Accounts = Record<string, Record<string, Record<string, Saved>>>

let read: () => Accounts | undefined = () => undefined
let write: () => void = () => {}
let account: () => string | undefined = () => undefined
let timer: ReturnType<typeof setTimeout> | undefined

export function initPersist(options: {
	read: typeof read
	write: typeof write
	account: typeof account
}) {
	;({ read, write, account } = options)
}

export function touch() {
	if (timer) return
	timer = setTimeout(flush, 1000)
}

export function flush() {
	if (!timer) return
	clearTimeout(timer)
	timer = undefined
	write()
}

export function savedChannel(channelId: string, create = false) {
	const accounts = read()
	const id = account()
	if (!accounts || !id) return
	if (create) {
		accounts[id] ??= {}
		accounts[id][channelId] ??= {}
	}
	return accounts[id]?.[channelId]
}

const iso = (time: any) => (time ? new Date(time.valueOf()).toISOString() : null)

// Converts a record back to the shape Discord loads messages in
function toRaw(r: any) {
	return {
		id: r.id,
		channel_id: r.channel_id,
		type: r.type ?? 0,
		content: r.content ?? '',
		flags: r.flags ?? 0,
		author: {
			id: r.author.id,
			username: r.author.username,
			discriminator: r.author.discriminator,
			avatar: r.author.avatar,
			global_name: r.author.globalName,
			bot: r.author.bot,
		},
		timestamp: iso(r.timestamp),
		edited_timestamp: iso(r.editedTimestamp),
		message_reference: r.messageReference ?? undefined,
		attachments: r.attachments ?? [],
		embeds: [],
		mentions: [],
		mention_roles: [],
		mention_everyone: false,
		pinned: false,
		tts: false,
	}
}

export function save(record: MessageRecord, log: Log, content?: string) {
	const channel = savedChannel(record.channel_id, true)
	if (!channel) return
	const message = toRaw(record)
	if (content !== undefined) message.content = content
	channel[record.id] = {
		deleted: log.deleted,
		highlighted: log.highlighted,
		edits: [...log.edits],
		removed: [...log.removedAttachments],
		message,
	}
	touch()
}

export function forget(channelId: string, id?: string) {
	const channel = savedChannel(channelId)
	if (!channel) return
	for (const key of id ? [id] : Object.keys(channel)) delete channel[key]
	touch()
}
