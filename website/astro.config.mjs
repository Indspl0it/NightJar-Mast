// @ts-check
import { defineConfig } from 'astro/config';
import starlight from '@astrojs/starlight';
import starlightLinksValidator from 'starlight-links-validator';
import mermaid from 'astro-mermaid';

const repo = 'https://github.com/Indspl0it/NightJar-Mast';

// GitHub Pages serves the site from https://indspl0it.github.io/NightJar-Mast/.
export default defineConfig({
	site: 'https://indspl0it.github.io',
	base: '/NightJar-Mast',
	trailingSlash: 'always',
	devToolbar: { enabled: false },
	integrations: [
		// Sequence and flow diagrams: Mermaid code blocks, rendered in the browser. It must come before Starlight.
		// One dark palette from the app theme serves the light and the dark page, as the SVG diagrams do.
		mermaid({
			theme: 'base',
			autoTheme: false,
			mermaidConfig: {
				fontFamily: 'Roboto, system-ui, sans-serif',
				sequence: { mirrorActors: false, messageAlign: 'center', noteAlign: 'left', useMaxWidth: true },
				flowchart: { curve: 'basis', useMaxWidth: true },
				themeVariables: {
					darkMode: true,
					background: '#111318',
					fontSize: '15px',
					primaryColor: '#1e2228',
					primaryTextColor: '#e2e6ee',
					primaryBorderColor: '#a6c8ff',
					secondaryColor: '#16191e',
					tertiaryColor: '#16191e',
					lineColor: '#808794',
					textColor: '#e2e6ee',
					actorBkg: '#1e2228',
					actorBorder: '#a6c8ff',
					actorTextColor: '#e2e6ee',
					actorLineColor: '#4a515c',
					signalColor: '#c4c8d0',
					signalTextColor: '#e2e6ee',
					labelBoxBkgColor: '#16191e',
					labelBoxBorderColor: '#4a515c',
					labelTextColor: '#9aa1ad',
					loopTextColor: '#9aa1ad',
					noteBkgColor: '#16191e',
					noteBorderColor: '#4a515c',
					noteTextColor: '#c4c8d0',
					activationBkgColor: '#2a3140',
					activationBorderColor: '#a6c8ff',
					edgeLabelBackground: '#111318',
					clusterBkg: '#16191e',
					clusterBorder: '#4a515c',
				},
			},
		}),
		starlight({
			head: [
				// Diagrams open full size on tap, so a reader on a phone can zoom into them.
				{
					tag: 'script',
					content: "document.addEventListener('DOMContentLoaded',()=>{for(const i of document.querySelectorAll('.sl-markdown-content img[src*=\".svg\"]')){if(i.closest('a'))continue;const a=document.createElement('a');a.href=i.currentSrc||i.src;a.target='_blank';a.rel='noopener';a.className='nj-diagram-link';i.replaceWith(a);a.append(i);}});",
				},
			],
			title: 'NightJar Mast',
			description:
				"NightJar Mast is a cellular security toolkit for rooted Android phones. It monitors the modem, hardens the radio configuration and gives direct access to the modem's diagnostic and control interfaces.",
			logo: {
				light: './src/assets/logo-light.svg',
				dark: './src/assets/logo-dark.svg',
				alt: 'NightJar Mast logo',
			},
			favicon: '/favicon.svg',
			social: [{ icon: 'github', label: 'GitHub', href: repo }],
			editLink: { baseUrl: `${repo}/edit/main/website/` },
			lastUpdated: false,
			components: { Hero: './src/components/Hero.astro' },
			customCss: ['./src/styles/custom.css'],
			plugins: [starlightLinksValidator()],
			sidebar: [
				{ label: 'Get started', items: ['intro', 'requirements', 'install', 'first-run'] },
				{ label: 'How Mast works', items: ['internals/architecture', 'internals/bridge', 'internals/detection-pipeline', 'internals/device-layer'] },
				{
					label: 'Features',
					items: [
						{ label: 'Monitoring', collapsed: true, items: ['features/monitoring', 'features/detectors-cells', 'features/detectors-encryption', 'features/detectors-identity', 'features/detectors-sim', 'features/detectors-signal-phone', 'features/rule-files', 'features/monitoring-gaps'] },
						{ label: 'Automation', collapsed: true, items: ['features/verdicts-levels', 'features/rules'] },
						{ label: 'Hardening and privacy', collapsed: true, items: ['features/shields', 'features/protect-actions', 'features/location-privacy', 'features/telemetry', 'features/carrier-sim', 'features/modem-hardening'] },
						{ label: 'Backup and restore', collapsed: true, items: ['features/restore'] },
						{ label: 'Evidence and history', collapsed: true, items: ['features/history', 'features/map-data', 'features/export'] },
						{ label: 'Research toolkit', collapsed: true, items: ['research/overview', 'research/qmi-nv', 'research/captures', 'research/cell-lock', 'research/replay', 'research/probe'] },
						{ label: 'Reference', collapsed: true, items: ['reference/glossary'] },
					],
				},
				{ label: 'Using Mast', items: ['guide/status', 'guide/check', 'guide/sim', 'guide/timeline', 'guide/map', 'guide/alert', 'guide/cell', 'guide/protect', 'guide/monitoring', 'guide/research', 'guide/settings', 'guide/notifications', 'guide/widgets'] },
				{ label: 'Safety and privacy', items: ['safety/radio-cautions', 'safety/privacy', 'safety/research-use'] },
				{ label: 'Help', items: ['help/troubleshooting', 'help/faq', 'help/compatibility'] },
				{ label: 'Developers', items: ['dev/building', 'dev/reproducible-builds', 'dev/contributing', 'dev/add-detector', 'dev/add-phone', 'dev/release'] },
				{ label: 'Project', items: ['changelog', 'security', 'license'] },
			],
		}),
	],
});
