import { UIRouterContext } from '@uirouter/react';
import React from 'react';
import ReactDOM from 'react-dom';

import type { IModalProps } from './Modal';
import { Modal } from './Modal';
import { ReactModal } from '../ReactModal';
import { DeckRuntimeContext } from '../../bootstrap/DeckRuntimeContext';
import type { DeckRuntimeServices } from '../../bootstrap/DeckRuntimeServices';
import { getDirectRouter } from '../../navigation/directRouter';

/** The Modal content Component will be passed these two props */
export interface IModalComponentProps<C = any, D = any> {
  // Close modal with a result value (i.e., OK button)
  closeModal?(result?: C): void;

  // Dismiss/reject modal (i.e., Cancel button)
  dismissModal?(result?: D): void;
}

interface ModalCloseResult<T> {
  status: 'CLOSED';
  closeResult: T;
}

interface ModalDismissResult<T> {
  status: 'DISMISSED';
  dismissResult?: T;
}

export type IModalResult<C, D> = ModalCloseResult<C> | ModalDismissResult<D>;

/**
 * An imperative API for showing a react component as a modal.
 *
 * @param ModalComponent the component to be rendered inside a modal
 * @param componentProps to pass to the ModalComponent
 * @param modalProps props to pass to the modal itself
 * @param runtimeServices optional Deck runtime services (defaults to the active runtime)
 * @returns {Promise<IModalResult<C, D>>}
 */
export const showModal = <P, C = any, D = any>(
  ModalComponent: React.ComponentType<P & IModalComponentProps<C, D>>,
  componentProps?: P,
  modalProps?: Omit<IModalProps, 'isOpen' | 'onRequestClose' | 'onAfterClose' | 'children'>,
  runtimeServices?: DeckRuntimeServices,
): Promise<IModalResult<C, D>> =>
  new Promise<IModalResult<C, D>>((resolve) => {
    const modalRuntimeServices = runtimeServices ?? ReactModal.getDefaultRuntimeServices();
    let mountNode = document.createElement('div');
    let show = false;
    let settled = false;

    function unmount() {
      if (!mountNode) {
        return;
      }

      const node = mountNode;
      mountNode = null;
      ReactModal.unregisterActiveModal(activeModal);
      try {
        ReactDOM.unmountComponentAtNode(node);
      } finally {
        node.remove();
      }
    }

    function onAfterClose() {
      unmount();
    }

    const handleResultWith = (resultHandler: (result: C | D) => IModalResult<C, D>) => (result: C | D) => {
      if (!mountNode || settled) {
        return;
      }

      settled = true;
      resolve(resultHandler(result));
      show = false;
      render();
    };

    const handleClose = handleResultWith((result: C) => ({ status: 'CLOSED', closeResult: result }));
    const handleDismiss = handleResultWith((result: D) => ({ status: 'DISMISSED', dismissResult: result }));
    const handleRequestClose = () => handleDismiss(null);
    const activeModal = {
      dismiss: (reason?: unknown) => handleDismiss(reason as D),
      forceUnmount: unmount,
    };

    function render() {
      if (!mountNode) {
        return;
      }
      const router = getDirectRouter();
      const hasExplicitWidth = Boolean(
        modalProps?.size || modalProps?.bsSize || modalProps?.maxWidth || modalProps?.dialogClassName,
      );
      const defaultMaxWidth = hasExplicitWidth ? undefined : 'min(1400px, calc(100vw - 128px))';
      const modal = (
        <Modal
          isOpen={show}
          maxWidth={defaultMaxWidth}
          onRequestClose={handleRequestClose}
          onAfterClose={onAfterClose}
          {...modalProps}
        >
          <ModalComponent {...componentProps} dismissModal={handleDismiss} closeModal={handleClose} />
        </Modal>
      );
      const runtimeModal = modalRuntimeServices ? (
        <DeckRuntimeContext.Provider value={{ services: modalRuntimeServices }}>{modal}</DeckRuntimeContext.Provider>
      ) : (
        modal
      );
      ReactDOM.render(
        router ? <UIRouterContext.Provider value={router}>{runtimeModal}</UIRouterContext.Provider> : runtimeModal,
        mountNode,
      );
    }

    ReactModal.registerActiveModal(activeModal);

    // Render once with show=false so enter transition animates cleanly on next tick
    render();

    setTimeout(() => {
      if (!mountNode || settled) {
        return;
      }

      show = true;
      render();
    });
  });
