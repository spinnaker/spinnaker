import { fireEvent, render, screen } from '@testing-library/react';
import React from 'react';

import { Modal } from './Modal';

describe('Modal', () => {
  it('supports show, onHide, bsSize and compound header/title/body/footer', () => {
    const onHide = vi.fn();
    render(
      <Modal show={true} onHide={onHide} bsSize="large" animation={false}>
        <Modal.Header>
          <Modal.Title>Confirm Action</Modal.Title>
        </Modal.Header>
        <Modal.Body>Body content</Modal.Body>
        <Modal.Footer>
          <button type="button">Done</button>
        </Modal.Footer>
      </Modal>,
    );

    const dialog = screen.getByRole('dialog');
    expect(dialog).toBeInTheDocument();
    expect(screen.getByRole('heading', { name: 'Confirm Action' })).toBeInTheDocument();
    expect(dialog.closest('.modal-dialog')).toHaveStyle({ maxWidth: '900px' });

    fireEvent.click(screen.getByRole('button', { name: 'Dismiss modal' }));
    expect(onHide).toHaveBeenCalledTimes(1);
  });

  it('closes only the top-most modal on Escape and respects defaultPrevented', () => {
    const onCloseOuter = vi.fn();
    const onCloseInner = vi.fn();

    render(
      <>
        <Modal isOpen={true} onRequestClose={onCloseOuter} animation={false}>
          <Modal.Body>Outer</Modal.Body>
        </Modal>
        <Modal isOpen={true} onRequestClose={onCloseInner} animation={false}>
          <Modal.Body>Inner</Modal.Body>
        </Modal>
      </>,
    );

    const preventedEvent = new KeyboardEvent('keydown', { key: 'Escape', keyCode: 27, cancelable: true });
    preventedEvent.preventDefault();
    document.dispatchEvent(preventedEvent);
    expect(onCloseInner).not.toHaveBeenCalled();
    expect(onCloseOuter).not.toHaveBeenCalled();

    fireEvent.keyDown(document, { key: 'Escape', keyCode: 27 });
    expect(onCloseInner).toHaveBeenCalledTimes(1);
    expect(onCloseOuter).not.toHaveBeenCalled();
  });

  it('clears stale aria-hidden when a pre-mounted nested modal opens inside an open modal', () => {
    const NestedExample = ({ innerOpen }: { innerOpen: boolean }) => (
      <Modal isOpen={true} onRequestClose={vi.fn()}>
        <Modal.Body>
          <span>Outer modal</span>
          <Modal isOpen={innerOpen} onRequestClose={vi.fn()}>
            <Modal.Body>
              <span>Inner modal</span>
            </Modal.Body>
          </Modal>
        </Modal.Body>
      </Modal>
    );

    const { rerender } = render(<NestedExample innerOpen={false} />);
    expect(screen.getAllByRole('dialog')).toHaveLength(1);

    rerender(<NestedExample innerOpen={true} />);
    const dialogs = screen.getAllByRole('dialog');
    expect(dialogs).toHaveLength(2);
    expect(screen.getByText('Inner modal').closest('[aria-hidden="true"]')).toBeNull();
  });

  it('stops portaled click events from bubbling to an ancestor trigger while letting native document listeners fire', () => {
    const parentClick = vi.fn();
    const documentClick = vi.fn();
    document.addEventListener('click', documentClick);

    try {
      render(
        <div onClick={parentClick}>
          <Modal isOpen={true} onRequestClose={vi.fn()} animation={false}>
            <Modal.Body>
              <button type="button">Inside</button>
            </Modal.Body>
          </Modal>
        </div>,
      );

      fireEvent.click(screen.getByRole('button', { name: 'Inside' }));
      expect(parentClick).not.toHaveBeenCalled();
      expect(documentClick).toHaveBeenCalledTimes(1);
    } finally {
      document.removeEventListener('click', documentClick);
    }
  });
});
