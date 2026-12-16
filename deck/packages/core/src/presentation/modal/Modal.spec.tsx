import { fireEvent, render, screen } from '@testing-library/react';
import React from 'react';

import '../../modal/modals.less';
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

  it('stretches container-fluid modal forms, nested modal-page forms, and bodies to full modal width', () => {
    render(
      <>
        <Modal show={true} onHide={vi.fn()} dialogClassName="modal-lg" animation={false}>
          <form className="container-fluid form-horizontal" data-testid="direct-form">
            <Modal.Header>
              <Modal.Title>Edit Application</Modal.Title>
            </Modal.Header>
            <Modal.Body className="container-fluid">Fields</Modal.Body>
          </form>
        </Modal>
        <Modal show={true} onHide={vi.fn()} dialogClassName="modal-lg" animation={false}>
          <div className="modal-page">
            <Modal.Header>
              <Modal.Title>New Application</Modal.Title>
            </Modal.Header>
            <form className="container-fluid" data-testid="nested-form">
              <Modal.Body>Fields</Modal.Body>
            </form>
          </div>
        </Modal>
      </>,
    );

    const directForm = screen.getByTestId('direct-form');
    const directDialogStyle = window.getComputedStyle(directForm.closest('.sp-dialog-content'));
    const directFormStyle = window.getComputedStyle(directForm);
    expect(directFormStyle.width).toBe(directDialogStyle.width);
    expect(directFormStyle.marginLeft).toBe('0px');
    expect(directFormStyle.marginRight).toBe('0px');
    expect(directFormStyle.paddingLeft).toBe('0px');
    expect(directFormStyle.paddingRight).toBe('0px');

    const nestedForm = screen.getByTestId('nested-form');
    const nestedDialogStyle = window.getComputedStyle(nestedForm.closest('.sp-dialog-content'));
    const nestedFormStyle = window.getComputedStyle(nestedForm);
    expect(nestedFormStyle.display).toBe('flex');
    expect(nestedFormStyle.flexDirection).toBe('column');
    expect(nestedFormStyle.width).toBe(nestedDialogStyle.width);
    expect(nestedFormStyle.marginLeft).toBe('0px');
    expect(nestedFormStyle.marginRight).toBe('0px');
    expect(nestedFormStyle.paddingLeft).toBe('0px');
    expect(nestedFormStyle.paddingRight).toBe('0px');

    const bodyStyle = window.getComputedStyle(directForm.querySelector('.ModalBody'));
    expect(bodyStyle.width).toBe(directDialogStyle.width);
    expect(bodyStyle.marginLeft).toBe('0px');
    expect(bodyStyle.marginRight).toBe('0px');
  });

  it('does not stretch a direct legacy .modal-close wrapper to full modal width', () => {
    render(
      <Modal show={true} onHide={vi.fn()} dialogClassName="modal-lg" animation={false}>
        <div className="modal-close close-button pull-right" data-testid="legacy-close">
          <button type="button" aria-label="Close">
            ×
          </button>
        </div>
        <Modal.Header closeButton={false}>
          <Modal.Title>Fragment Modal</Modal.Title>
        </Modal.Header>
        <Modal.Body>Body</Modal.Body>
      </Modal>,
    );

    const legacyClose = screen.getByTestId('legacy-close');
    const closeStyle = window.getComputedStyle(legacyClose);
    expect(closeStyle.display).not.toBe('flex');
    expect(closeStyle.flexDirection).not.toBe('column');
    expect(closeStyle.flexGrow).not.toBe('1');
    expect(closeStyle.position).toBe('absolute');
  });

  it('constrains task monitor overlay modals within the dialog so the footer stays visible', () => {
    render(
      <Modal show={true} onHide={vi.fn()} animation={false}>
        <div>
          <div className="overlay overlay-modal vertical" data-testid="task-overlay">
            <Modal.Header closeButton={false}>
              <Modal.Title>Scaling deployment</Modal.Title>
            </Modal.Header>
            <Modal.Body>Task status</Modal.Body>
            <Modal.Footer>
              <button type="button" className="btn btn-primary">
                Close
              </button>
            </Modal.Footer>
          </div>
          <Modal.Header>
            <Modal.Title>Confirm</Modal.Title>
          </Modal.Header>
          <Modal.Body>Short body</Modal.Body>
        </div>
      </Modal>,
    );

    const overlay = screen.getByTestId('task-overlay');
    const overlayStyle = window.getComputedStyle(overlay);
    expect(overlayStyle.display).toBe('flex');
    expect(overlayStyle.flexDirection).toBe('column');
    expect(overlayStyle.minHeight).toBe('0px');
    expect(overlayStyle.maxHeight).toBe('100%');
    expect(overlayStyle.overflow).toBe('hidden');
  });
});
