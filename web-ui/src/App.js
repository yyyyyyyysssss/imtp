import './styles/theme.css';
import './App.css';
import router from './router/router';
import { Provider } from 'react-redux';
import store from './redux/store';
import { RouterProvider } from 'react-router-dom';
import { useEffect } from 'react';
import { clearSession } from './utils/authSession';
import { ThemeProvider } from './context/ThemeContext';

function App() {
  useEffect(() => {
    if (window.electronAPI) {
      window.electronAPI.onQuit(() => {
        clearSession();
      });
    }
  }, []);

  return (
    <ThemeProvider>
      <Provider store={store}>
        <RouterProvider
          router={router}
          future={{
            v7_startTransition: true,
            v7_relativeSplatPath: true
          }}
        />
      </Provider>
    </ThemeProvider>
  );
}

export default App;
