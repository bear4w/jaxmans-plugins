import { Dispatcher } from '@valenced/discord/common/flux'
import { onFluxEventDispatched, Stores } from '@valenced/discord/flux'
import { setDimmed } from './native'
import { forget, save, savedChannel, touch } from './persist'
import type { DiscordModules } from '@valenced/discord/types'
import type { Settings } from './shared'

export interface Attachment {
	id: string
}

export interface MessageRecord {
	id: string
	channel_id: string
	content: string
	state: string
	flags: number
	author: { id: string; bot?: boolean }
	attachments: Attachment[]
}

export interface Log {
	channelId: string
	deleted: boolean
	/** Whether deleted text and attachments are styled */
	highlighted: boolean
	/** Previous versions, oldest first */
	edits: string[]
	removedAttachments: Set<string>
}

interface DeletePayload {
	id: string
	channelId: string
	guildId?: string
}

interface BulkDeletePayload {
	ids: string[]
	channelId: string
	guildId?: string
}

interface UpdatePayload {
	message?: {
		id: string
		channel_id: string
		content?: string
		attachments?: Attachment[]
	}
}

const EphemeralFlag = 1 << 6

const MessageStore = () =>
	Stores.MessageStore as DiscordModules.Flux.Store<{
		getMessage(channelId: string, messageId: string): MessageRecord | undefined
	}>

const AuthenticationStore = () =>
	Stores.AuthenticationStore as DiscordModules.Flux.Store<{ getId(): string }>

const logs = new Map<string, Log>()

// Messages changed without a change Discord would notice in the record
const changed = new Set<string>()

// Messages whose events the logger lets through, for removing logs
const bypassed = new Set<string>()

export const getLog = (id: string) => logs.get(id)

export const takeChanged = (id: string) => changed.delete(id)

function logOf({ id, channel_id }: MessageRecord) {
	let log = logs.get(id)
	if (!log) {
		log = {
			channelId: channel_id,
			deleted: false,
			highlighted: true,
			edits: [],
			removedAttachments: new Set(),
		}
		logs.set(id, log)
	}

	return log
}

function shouldLog(record: MessageRecord, settings: Settings) {
	if (settings.ignoreBots && record.author.bot) return false
	return (
		!settings.ignoreSelf || record.author.id !== AuthenticationStore().getId()
	)
}

function keepDeleted(channelId: string, id: string, settings: Settings) {
	const record = MessageStore().getMessage(channelId, id)
	if (!record || bypassed.has(id)) return false
	// Self deletes are dispatched again once the gateway confirms them
	if (logs.get(id)?.deleted) return true
	// Unsent and ephemeral messages are dismissed, not deleted
	if (record.state !== 'SENT' || record.flags & EphemeralFlag) return false
	if (!shouldLog(record, settings)) return false

	const log = logOf(record)
	log.deleted = true
	save(record, log)
	changed.add(id)
	return true
}

// Regenerates the row, which only reaches native if the message is marked changed
const rerender = (channelId: string, id: string, guildId?: string) => ({
	type: 'MESSAGE_UPDATE',
	guildId,
	message: { id, channel_id: channelId },
})

// Removed attachments stay in the record, so Discord can still open them
function keepRemovedAttachments(
	record: MessageRecord,
	update: NonNullable<UpdatePayload['message']>,
) {
	const ids = new Set(update.attachments!.map(attachment => attachment.id))
	const removed = record.attachments.filter(({ id }) => !ids.has(id))
	if (!removed.length) return

	const log = logOf(record)
	for (const { id } of removed) log.removedAttachments.add(id)
	changed.add(record.id)
	save(record, log, update.content)
	update.attachments = [...update.attachments!, ...removed]
}

export function toggleHighlight(record: MessageRecord, guildId?: string) {
	const log = logs.get(record.id)
	if (!log) return

	log.highlighted = !log.highlighted
	save(record, log)
	changed.add(record.id)
	Dispatcher.dispatch(rerender(record.channel_id, record.id, guildId))
}

/** Forgets the message's log, really deleting it if it was deleted. */
export function removeLog(record: MessageRecord, guildId?: string) {
	const log = logs.get(record.id)
	if (!log) return

	logs.delete(record.id)
	forget(record.channel_id, record.id)
	changed.add(record.id)
	bypassed.add(record.id)
	setDimmed([record.id, ...record.attachments.map(({ id }) => id)], false)

	try {
		if (log.deleted)
			Dispatcher.dispatch({
				type: 'MESSAGE_DELETE',
				id: record.id,
				channelId: record.channel_id,
				guildId,
			})
		else
			Dispatcher.dispatch({
				type: 'MESSAGE_UPDATE',
				guildId,
				message: {
					id: record.id,
					channel_id: record.channel_id,
					attachments: record.attachments.filter(
						({ id }) => !log.removedAttachments.has(id),
					),
				},
			})
	} finally {
		bypassed.delete(record.id)
	}
}

export function hasChannelLogs(channelId: string) {
	for (const log of logs.values()) if (log.channelId === channelId) return true
	return Object.keys(savedChannel(channelId) ?? {}).length > 0
}

export function clearChannelLogs(channelId: string, guildId?: string) {
	for (const [id, log] of logs) {
		if (log.channelId !== channelId) continue

		const record = MessageStore().getMessage(channelId, id)
		if (record) removeLog(record, guildId)
		else logs.delete(id)
	}
	forget(channelId)
}

interface LoadPayload {
	type: string
	channelId: string
	messages: any[]
	hasMoreBefore?: boolean
	hasMoreAfter?: boolean
	isBefore?: boolean
	isAfter?: boolean
}

// Snowflakes are numbers too large to compare as numbers
const compare = (a: string, b: string) =>
	a.length - b.length || (a < b ? -1 : a > b ? 1 : 0)

// Puts saved logs back into a batch of loaded messages (newest first)
function restore(payload: LoadPayload) {
	const { channelId, messages, isBefore, isAfter } = payload
	const channel = savedChannel(channelId)
	if (!channel) return payload

	const present = new Map(messages.map(m => [m.id, m]))
	const loaded: MessageRecord[] =
		(MessageStore() as any).getMessages(channelId)?.toArray() ?? []

	// The range of history this batch covers
	let low = messages[messages.length - 1]?.id
	let high = messages[0]?.id
	if (isAfter) low = loaded[loaded.length - 1]?.id ?? low
	if (isBefore) high = loaded[0]?.id ?? high
	const openStart = !isAfter && !payload.hasMoreBefore
	const openEnd = !isBefore && !payload.hasMoreAfter

	const added: any[] = []
	for (const [id, saved] of Object.entries(channel)) {
		const current = present.get(id)
		if (!current) {
			if (!saved.deleted) continue
			if (!openStart && (!low || compare(id, low) < 0)) continue
			if (!openEnd && (!high || compare(id, high) > 0)) continue
			added.push(saved.message)
		}

		const edits = [...saved.edits]
		// Edited while the logger wasn't running
		const edited = current && current.content !== saved.message.content
		if (edited && saved.message.content) edits.push(saved.message.content)

		const log: Log = {
			channelId,
			deleted: !current && saved.deleted,
			highlighted: saved.highlighted,
			edits,
			removedAttachments: new Set(saved.removed),
		}
		logs.set(id, log)
		changed.add(id)

		if (current) {
			// Keep removed attachments openable
			for (const attachment of saved.message.attachments)
				if (
					log.removedAttachments.has(attachment.id) &&
					!current.attachments?.some((a: any) => a.id === attachment.id)
				)
					current.attachments = [...(current.attachments ?? []), attachment]
			if (edited) {
				saved.edits = [...edits]
				saved.message = current
				touch()
			}
		}
	}

	if (!added.length) return payload
	return {
		...payload,
		messages: [...messages, ...added].sort((a, b) => compare(b.id, a.id)),
	}
}

export function interceptMessages(settings: () => Settings) {
	let account: string | undefined

	return [
		// Another account must not see this account's logs
		onFluxEventDispatched('CONNECTION_OPEN', payload => {
			const id = AuthenticationStore().getId()
			if (account && account !== id) resetLogs()
			account = id
			return payload
		}),
		onFluxEventDispatched<LoadPayload>('LOAD_MESSAGES_SUCCESS', payload =>
			restore(payload),
		),
		onFluxEventDispatched<DeletePayload>('MESSAGE_DELETE', payload => {
			const { id, channelId, guildId } = payload
			if (!settings().logDeletes || !keepDeleted(channelId, id, settings()))
				return payload

			return rerender(channelId, id, guildId) as unknown as typeof payload
		}),
		onFluxEventDispatched<BulkDeletePayload>('MESSAGE_DELETE_BULK', payload => {
			const { ids, channelId, guildId } = payload
			if (!settings().logDeletes) return payload

			const kept = new Set(
				ids.filter(id => keepDeleted(channelId, id, settings())),
			)
			if (!kept.size) return payload

			// Can't dispatch in the middle of a dispatch
			Promise.resolve().then(() => {
				for (const id of kept)
					Dispatcher.dispatch(rerender(channelId, id, guildId))
			})

			const rest = ids.filter(id => !kept.has(id))
			if (rest.length) return { ...payload, ids: rest }
		}),
		onFluxEventDispatched<UpdatePayload>('MESSAGE_UPDATE', payload => {
			const update = payload.message
			const record =
				update?.id && MessageStore().getMessage(update.channel_id, update.id)
			if (
				!update ||
				!record ||
				bypassed.has(record.id) ||
				!shouldLog(record, settings())
			)
				return payload

			const { logEdits, logDeletes } = settings()

			if (
				logEdits &&
				record.content &&
				update.content !== undefined &&
				update.content !== record.content
			)
			{
				const log = logOf(record)
				log.edits.push(record.content)
				save(record, log, update.content)
			}

			if (logDeletes && update.attachments)
				keepRemovedAttachments(record, update)

			return payload
		}),
	]
}

export function resetLogs() {
	logs.clear()
	changed.clear()
}
