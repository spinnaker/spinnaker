export class ScrollToService {
  public static toDomId(id: string) {
    return id.replace(/[\W]/g, '-');
  }

  public static scrollTo(selector: string, scrollableContainer: string, offset = 0, delay = 0): void {
    setTimeout(() => {
      const elem = document.querySelector(selector);
      if (!elem) {
        return;
      }
      const content = scrollableContainer ? elem.closest(scrollableContainer) : document.scrollingElement;
      if (!content) {
        return;
      }
      // Container offsets are page-relative; the page's own scrollTop already includes window.scrollY.
      const pageScroll = scrollableContainer ? window.scrollY : 0;
      const top = content.scrollTop + elem.getBoundingClientRect().top + pageScroll - offset;
      if (typeof content.scrollTo === 'function') {
        content.scrollTo({ top, behavior: 'smooth' });
      } else {
        content.scrollTop = top;
      }
    }, delay);
  }
}
