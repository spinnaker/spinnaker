import { UIRouterReact } from '@uirouter/react';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import React from 'react';

import { createDeckRuntime } from '../../bootstrap/DeckRuntime';
import { DeckRuntimeContext } from '../../bootstrap/DeckRuntimeContext';
import { SpelText } from './SpelText';

describe('SpelText', () => {
  it('unmounts safely while autocomplete setup is still pending', async () => {
    const runtime = createDeckRuntime(new UIRouterReact());
    let resolveExecution: (execution: any) => void;
    vi.spyOn(runtime.services.executionService, 'getLastExecutionForApplicationByConfigId').mockReturnValue(
      new Promise((resolve) => (resolveExecution = resolve)) as any,
    );
    const { unmount } = render(
      <DeckRuntimeContext.Provider value={runtime}>
        <SpelText
          placeholder="Expression"
          value=""
          onChange={() => undefined}
          pipeline={{ id: 'pipeline-id', application: 'app' } as any}
          docLink={false}
        />
      </DeckRuntimeContext.Provider>,
    );

    unmount();
    resolveExecution(null);
    await Promise.resolve();

    runtime.dispose();
  });

  it('uses runtime execution data for visible autocomplete suggestions', async () => {
    const runtime = createDeckRuntime(new UIRouterReact());
    const getLastExecution = vi
      .spyOn(runtime.services.executionService, 'getLastExecutionForApplicationByConfigId')
      .mockResolvedValue({
        id: 'execution-id',
        stages: [],
        context: { deploymentDetails: { region: 'us-east-1' } },
      } as any);
    const Harness = () => {
      const [value, setValue] = React.useState('');
      return (
        <DeckRuntimeContext.Provider value={runtime}>
          <SpelText
            placeholder="Expression"
            value={value}
            onChange={setValue}
            pipeline={{ id: 'pipeline-id', application: 'app', stages: [] } as any}
            docLink={false}
          />
        </DeckRuntimeContext.Provider>
      );
    };
    render(<Harness />);
    const input = screen.getByPlaceholderText('Expression');
    await waitFor(() => expect(getLastExecution).toHaveBeenCalledWith('app', 'pipeline-id'));
    await Promise.resolve();
    await Promise.resolve();

    await userEvent.type(input, 'deployedServerGroups');

    expect(await screen.findByText(/region/)).toBeInTheDocument();
    runtime.dispose();
  });

  describe('suggestions', () => {
    let runtime: ReturnType<typeof createDeckRuntime>;
    let onChange: ReturnType<typeof vi.fn>;

    beforeEach(() => {
      runtime = createDeckRuntime(new UIRouterReact());
      vi.spyOn(runtime.services.executionService, 'getLastExecutionForApplicationByConfigId').mockResolvedValue({
        id: 'execution-id',
        stages: [],
      } as any);
      onChange = vi.fn();
    });

    afterEach(() => runtime.dispose());

    async function renderSpelText() {
      const Harness = () => {
        const [value, setValue] = React.useState('');
        return (
          <DeckRuntimeContext.Provider value={runtime}>
            <div data-testid="outside">outside</div>
            <SpelText
              placeholder="Expression"
              value={value}
              onChange={(next) => {
                onChange(next);
                setValue(next);
              }}
              pipeline={{ id: 'pipeline-id', application: 'app', stages: [] } as any}
              docLink={false}
            />
          </DeckRuntimeContext.Provider>
        );
      };
      const user = userEvent.setup();
      render(<Harness />);
      const input = screen.getByPlaceholderText('Expression') as HTMLInputElement;
      // Helper functions only exist once the pipeline's last execution has loaded.
      await waitFor(async () => {
        await user.clear(input);
        await user.type(input, '#to');
        expect(screen.queryByRole('listbox')).toBeInTheDocument();
      });
      return { input, user };
    }

    const options = () => screen.getAllByRole('option').map((option) => option.textContent.trim());
    const activeOption = () => screen.getByRole('option', { selected: true }).textContent.trim();

    it('lists matching helper functions with the first one active', async () => {
      const { input } = await renderSpelText();

      expect(options()).toEqual(['#toBoolean', '#toFloat', '#toInt', '#toJson', '#toBase64']);
      expect(activeOption()).toBe('#toBoolean');
      expect(input).toHaveAttribute('aria-activedescendant', screen.getAllByRole('option')[0].id);
    });

    it('moves through suggestions with the arrow keys, wrapping at either end', async () => {
      const { user } = await renderSpelText();

      await user.keyboard('{ArrowDown}');
      expect(activeOption()).toBe('#toFloat');
      await user.keyboard('{ArrowUp}{ArrowUp}');
      expect(activeOption()).toBe('#toBase64');
      await user.keyboard('{ArrowDown}');
      expect(activeOption()).toBe('#toBoolean');
    });

    it('inserts the active suggestion on Enter and leaves the caret inside it', async () => {
      const { input, user } = await renderSpelText();

      await user.keyboard('{ArrowDown}{Enter}');

      expect(onChange).toHaveBeenLastCalledWith("#toFloat( '' )");
      expect(input).toHaveValue("#toFloat( '' )");
      expect(input.selectionStart).toBe("#toFloat( '".length);
      expect(screen.queryByRole('listbox')).not.toBeInTheDocument();
    });

    it('inserts a suggestion when it is clicked', async () => {
      const { input, user } = await renderSpelText();

      await user.click(screen.getByRole('option', { name: '#toJson' }));

      expect(input).toHaveValue('#toJson()');
      expect(input).toHaveFocus();
      expect(screen.queryByRole('listbox')).not.toBeInTheDocument();
    });

    it('closes on Escape without changing the value', async () => {
      const { input, user } = await renderSpelText();

      await user.keyboard('{Escape}');

      expect(screen.queryByRole('listbox')).not.toBeInTheDocument();
      expect(input).toHaveValue('#to');
    });

    it('closes when clicking elsewhere on the page', async () => {
      const { user } = await renderSpelText();

      await user.click(screen.getByTestId('outside'));

      expect(screen.queryByRole('listbox')).not.toBeInTheDocument();
    });
  });
});
