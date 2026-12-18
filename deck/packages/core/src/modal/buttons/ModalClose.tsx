import React from 'react';

export const ModalClose = ({ dismiss }: { dismiss: () => void }) => (
  <div className="modal-close close-button pull-right">
    <button className="sp-modal-close-legacy" type="button" aria-label="Dismiss modal" onClick={dismiss}>
      <svg width="16" height="16" viewBox="0 0 16 16" fill="none" aria-hidden="true">
        <path d="M4 4l8 8M12 4l-8 8" stroke="currentColor" strokeWidth="1.75" strokeLinecap="round" />
      </svg>
    </button>
  </div>
);
