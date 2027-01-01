/// <reference types="@valenced/themes-api" />

export default plugin({
	preInit({ themes }) {
		themes.registerGroup('iphone', { name: 'iPhone' })
		themes.registerEmojiPack('iphone', 'apple', {
			name: 'iPhone Emojis',
			description: 'Apple-style emojis',
			images: 'assets/emoji',
		})
	},
})
