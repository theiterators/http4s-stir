// @ts-check
// Note: type annotations allow type checking and IDEs autocompletion

const {themes: prismThemes} = require('prism-react-renderer');

const projectTitle = 'http4s-stir';
const organizationName = 'theiterators';
const editDocsUrl = 'https://github.com/theiterators/http4s-stir/tree/master/docs/';
const docsPath = '../docs';
const navbarTitle = 'http4s-stir';
const projectGitHubUrl = 'https://github.com/theiterators/http4s-stir';

/** @type {import('@docusaurus/types').Config} */
const config = {
  title: 'http4s-stir',
  tagline: 'Pekko HTTP (Akka HTTP) style DSL directives for http4s with cats-effect IO',
  url: 'https://www.iteratorshq.com',
  baseUrl: '/open-source/http4s-stir/docs/',
  trailingSlash: false,
  // The site is built for www.iteratorshq.com/open-source/http4s-stir/docs/ and hosted on GitHub
  // Pages, which iteratorshq.com reads from. A visitor who opens the github.io address directly is
  // sent to the same page on iteratorshq.com.
  headTags: [
    {
      tagName: 'script',
      attributes: {},
      innerHTML:
        "if (location.hostname.endsWith('github.io')) { location.replace('https://www.iteratorshq.com/open-source/http4s-stir/docs/' + location.pathname.replace(/^\\/http4s-stir\\/?/, '') + location.search + location.hash); }",
    },
  ],
  onBrokenLinks: 'throw',
  onBrokenMarkdownLinks: 'warn',
  favicon: 'https://raw.githubusercontent.com/theiterators/http4s-stir/master/logo.png',
  organizationName: organizationName,
  projectName: 'http4s-stir',

  presets: [
    [
      'classic',
      /** @type {import('@docusaurus/preset-classic').Options} */
      ({
        docs: {
          routeBasePath: '/',
          sidebarPath: require.resolve('./sidebars.js'),
          path: docsPath,
          editUrl: editDocsUrl,
          showLastUpdateAuthor: false,
          showLastUpdateTime: false,
        },
        blog: false,
        pages: false,
        theme: {
          customCss: require.resolve('./src/css/custom.css'),
        },
      }),
    ],
  ],
  themeConfig:
    /** @type {import('@docusaurus/preset-classic').ThemeConfig} */
    ({
      image: 'img/social-card.png',
      metadata: [
        {property: 'og:type', content: 'website'},
        {property: 'og:site_name', content: 'http4s-stir'},
        {property: 'og:image:width', content: '1280'},
        {property: 'og:image:height', content: '640'},
        {property: 'og:image:alt', content: 'http4s-stir by Iterators. Keep the Pekko HTTP routing style when you move to http4s.'},
        {name: 'twitter:image:alt', content: 'http4s-stir by Iterators. Keep the Pekko HTTP routing style when you move to http4s.'},
        {name: 'twitter:site', content: '@iteratorshq'},
      ],
      navbar: {
        title: navbarTitle,
        logo: {
          alt: 'http4s-stir',
          src: 'https://raw.githubusercontent.com/theiterators/http4s-stir/master/logo.png',
        },
        items: [
          {
            to: '/',
            position: 'left',
            label: 'Documentation',
          },
          {
            href: 'https://www.iteratorshq.com/open-source/',
            label: 'Iterators open source',
            position: 'right',
          },
          {
            href: projectGitHubUrl,
            label: 'GitHub',
            position: 'right',
          },
        ],
      },
      sidebar: {
        hideable: true,
      },
      footer: {
        style: 'dark',
        links: [
          {
            title: 'Docs',
            items: [
              {
                label: 'Introduction',
                to: '/',
              },
            ],
          },
          {
            title: 'Community',
            items: [
              {
                label: 'Twitter',
                href: 'https://twitter.com/iteratorshq',
              },
              {
                label: 'GitHub',
                href: projectGitHubUrl,
              }
            ],
          },
          {
            title: 'Iterators',
            items: [
              {
                label: 'Iterators open source',
                href: 'https://www.iteratorshq.com/open-source/',
              },
              {
                label: 'Work with Iterators',
                href: 'https://www.iteratorshq.com/contact/',
              },
            ],
          },
        ],
        copyright: `Copyright \u00a9 ${new Date().getFullYear()} <a href="https://www.iteratorshq.com">Iterators</a> sp. z o.o.`,
      },
      prism: {
        theme: prismThemes.github,
        darkTheme: prismThemes.dracula,
        additionalLanguages: ['java','scala']
      },
    }),
};

module.exports = config;
