import { ScrollToService } from './scrollTo.service';

describe('ScrollToService', () => {
  let host: HTMLElement;

  beforeEach(() => {
    host = document.createElement('div');
    host.innerHTML = `
      <div class="container" style="height: 60px; overflow-y: scroll">
        <div style="height: 100px"></div>
        <div data-page-id="target">Target</div>
      </div>
    `;
    document.body.appendChild(host);
    vi.spyOn(window, 'setTimeout').mockImplementation((callback: TimerHandler) => {
      if (typeof callback === 'function') {
        callback();
      }
      return 0;
    });
  });

  afterEach(() => {
    host.remove();
  });

  it('schedules scrolls with a local native timeout', () => {
    ScrollToService.scrollTo('[data-page-id=target]', '.container', 0, 25);

    expect(window.setTimeout).toHaveBeenCalledWith(expect.any(Function), 25);
  });

  it('scrolls the closest matching container to the target, less the offset', () => {
    const container = host.querySelector<HTMLElement>('.container');
    const target = host.querySelector<HTMLElement>('[data-page-id=target]');
    container.scrollTop = 10;
    container.scrollTo = vi.fn();
    vi.spyOn(target, 'getBoundingClientRect').mockReturnValue({ top: 150 } as DOMRect);
    vi.spyOn(window, 'scrollY', 'get').mockReturnValue(200);

    ScrollToService.scrollTo('[data-page-id=target]', '.container', 40);

    expect(container.scrollTo).toHaveBeenCalledWith({ top: 10 + 150 + 200 - 40, behavior: 'smooth' });
  });

  it('counts the page scroll once when scrolling the page itself', () => {
    // jsdom has no document.scrollingElement; browsers do.
    const page = { scrollTop: 200, scrollTo: vi.fn() };
    Object.defineProperty(document, 'scrollingElement', { configurable: true, get: () => page });
    const target = host.querySelector<HTMLElement>('[data-page-id=target]');
    vi.spyOn(window, 'scrollY', 'get').mockReturnValue(200);
    vi.spyOn(target, 'getBoundingClientRect').mockReturnValue({ top: 150 } as DOMRect);

    try {
      ScrollToService.scrollTo('[data-page-id=target]', '', 40);
    } finally {
      delete (document as any).scrollingElement;
    }

    expect(page.scrollTo).toHaveBeenCalledWith({ top: 200 + 150 - 40, behavior: 'smooth' });
  });
});
