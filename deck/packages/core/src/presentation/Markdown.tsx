import { HtmlRenderer, Parser } from 'commonmark';
import DOMPurify from 'dompurify';
import { escape } from 'lodash';
import React from 'react';

import './Markdown.less';

export interface IMarkdownProps {
  [key: string]: any;

  /** markdown */
  message: string;

  /** Display the text of embedded HTML without its markup. Markdown and code spans retain their formatting. */
  stripHtml?: boolean;

  /** optional tag */
  tag?: string;

  /** trim the contents before generating markdown; markdown treats four leading spaces as a <pre> tag, so if you are
   *  using string templates and the content starts on a new line, you probably want this set to true */
  trim?: boolean;

  /** The className(s) to apply to the tag (.Markdown class is always applied) */
  className?: string;

  /** Options passed to DOMPurify. Examples: https://github.com/cure53/DOMPurify/tree/master/demos#what-is-this */
  options?: DOMPurify.Config;
}

function htmlToText(html: string): string {
  // Keep block boundaries until text extraction so compact HTML doesn't join adjacent words.
  const fragment = DOMPurify.sanitize(html, {
    FORBID_TAGS: ['style', 'title', 'template'],
    RETURN_DOM_FRAGMENT: true,
  });
  const blocks = fragment.querySelectorAll(
    'address, article, aside, blockquote, br, caption, dd, details, div, dl, dt, fieldset, figcaption, figure, ' +
      'footer, form, h1, h2, h3, h4, h5, h6, header, hr, li, main, nav, ol, p, pre, section, summary, table, td, th, tr, ul',
  );
  blocks.forEach((block) => {
    block.before(' ');
    block.after(' ');
  });
  return fragment.textContent;
}

/**
 * Renders markdown into a div (or some other tag)
 * Extra props are passed through to the rendered tag
 */
export function Markdown(props: IMarkdownProps) {
  const { message, tag: tagProp, className: classNameProp, trim, stripHtml, tag = 'div', ...rest } = props;

  const parser = React.useMemo(() => new Parser(), []);
  const renderer = React.useMemo(() => new HtmlRenderer({ softbreak: '<br />' }), []);
  const className = `Markdown ${classNameProp || ''}`;

  if (message == null) {
    return null;
  }

  const parseable = trim ? message.trim() : message;

  const restProps = rest as React.DOMAttributes<any>;
  // Blank lines and indentation in an HTML document are page layout, not Markdown code blocks.
  if (stripHtml && /^\s*<(?:!doctype\s+html|html)(?=[\s>])/i.test(parseable)) {
    return React.createElement(tag, { ...restProps, className }, htmlToText(parseable));
  }

  const parsed = parser.parse(parseable.toString());
  if (stripHtml) {
    const walker = parsed.walker();
    for (let event = walker.next(); event; event = walker.next()) {
      const { node } = event;
      if (node.type === 'html_block' || node.type === 'html_inline') {
        node.literal = escape(htmlToText(node.literal));
      }
    }
  }
  const rendered = renderer.render(parsed);
  restProps.dangerouslySetInnerHTML = {
    __html: DOMPurify.sanitize(rendered, { ...props.options, RETURN_DOM_FRAGMENT: false, RETURN_DOM: false }),
  };

  return React.createElement(tag, { ...restProps, className });
}

export const toMarkdown = (message: string, options: DOMPurify.Config = {}, inline = false) => (
  <Markdown message={message} tag={inline ? 'span' : 'div'} options={options} />
);
